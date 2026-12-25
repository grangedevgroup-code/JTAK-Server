package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.core.Missions;
import org.jtak.cot.CotEvent;
import org.jtak.http.HttpException;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.Collection;
import org.jtak.store.Files;
import org.jtak.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.SIGNED_IN;

/** Device profiles: named sets of files sent to devices on enrollment, on connect, or for one tool. */
final class DeviceProfileRoutes {
    private static final int MAX_NAME_CHARS = 128;
    static final String ENROLLMENT = "ENROLLMENT";
    static final String CONNECTION = "CONNECTION";
    static final String TOOL = "TOOL";
    private static final String PROFILE_TYPE = "com.bbn.marti.device.profile.model.Profile";
    private static final String FILE_TYPE = "com.bbn.marti.device.profile.model.ProfileFile";

    private final Api api;
    private Collection profiles;
    private Files files;

    DeviceProfileRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        String b = "/Marti/api/device/profile";
        r.add("GET", b, ADMIN, this::list);
        r.add("GET", b + "/directories", ADMIN, q -> Response.apiResult("java.lang.String", validDirectories()));
        r.add("GET", b + "/tool/{tool}", SIGNED_IN, q -> toolPackage(q, false));
        r.add("GET", b + "/tool/{tool}/file", SIGNED_IN, q -> toolPackage(q, true));
        r.add("GET", "/Marti/api/tls/profile/tool/{tool}/file", SIGNED_IN, q -> toolPackage(q, true));
        r.add("GET", b + "/{name}", ADMIN, q -> Response.apiResult(PROFILE_TYPE, json(load(q))));
        r.add("POST", b + "/{name}", ADMIN, this::create);
        r.add("PUT", b + "/{name}", ADMIN, this::update);
        r.add("DELETE", b + "/{name}", ADMIN, this::delete);
        r.add("GET", b + "/{name}/files", ADMIN, this::listFiles);
        r.add("PUT", b + "/{name}/file", ADMIN, this::addFile);
        r.add("GET", b + "/{name}/file/{id}", ADMIN, this::getFile);
        r.add("DELETE", b + "/{name}/file/{id}", ADMIN, this::deleteFile);
        r.add("GET", b + "/{name}/directories", ADMIN, q -> Response.apiResult("java.lang.String", Json.strings(load(q), "directories")));
        r.add("DELETE", b + "/{name}/directories", ADMIN, this::clearDirectories);
        r.add("PUT", b + "/{name}/directories/{dirs}", ADMIN, this::setDirectories);
        r.add("POST", b + "/{name}/send", ADMIN, this::send);
        r.add("GET", b + "/{name}/missionpackage", ADMIN, this::missionPackage);
    }

    private synchronized Collection profiles() throws IOException {
        if (profiles == null) {
            profiles = api.server.store("device-profiles.jsonl");
        }
        return profiles;
    }

    private synchronized Files files() throws IOException {
        if (files == null) {
            files = new Files(api.server.dataDir.resolve("profile-files"));
        }
        return files;
    }

    private Path dirRoot() throws IOException {
        Path root = api.server.dataDir.resolve("profiles");
        java.nio.file.Files.createDirectories(root);
        return root;
    }

    // Lookups.

    private Map<String, Object> byName(String name) throws IOException {
        for (Map<String, Object> p : profiles().values()) {
            if (Json.str(p, "name", "").equalsIgnoreCase(name)) {
                return p;
            }
        }
        return null;
    }

    private Map<String, Object> load(Request q) throws IOException {
        Map<String, Object> p = byName(q.param("name"));
        if (p == null) {
            throw new HttpException(404, "no profile named " + q.param("name"));
        }
        return p;
    }

    private static String id(Map<String, Object> p) {
        return Long.toString(Json.num(p, "id", 0));
    }

    private List<Map<String, Object>> filesOf(Map<String, Object> p) throws IOException {
        long pid = Json.num(p, "id", 0);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> f : files().all()) {
            if (Json.num(f, "profileId", -1) == pid) {
                out.add(f);
            }
        }
        out.sort(Comparator.comparingLong(f -> Json.num(f, "fileId", 0)));
        return out;
    }

    private void save(Map<String, Object> p) throws IOException {
        p.put("updated", Instant.now().toString());
        profiles().put(id(p), p);
    }

    private Map<String, Object> json(Map<String, Object> p) {
        return Json.map("id", Json.num(p, "id", 0), "name", Json.str(p, "name", ""),
                "active", Json.bool(p, "active", true), "applyOnEnrollment", Json.bool(p, "applyOnEnrollment", false),
                "applyOnConnect", Json.bool(p, "applyOnConnect", false), "type", Json.str(p, "type", CONNECTION),
                "updated", Missions.iso(CotEvent.time(Json.str(p, "updated", ""))), "tool", Json.str(p, "tool", ""),
                "groupNames", Json.strings(p, "groups"));
    }

    private static Map<String, Object> fileJson(Map<String, Object> f) {
        return Json.map("id", Json.num(f, "fileId", 0), "profileId", Json.num(f, "profileId", 0),
                "name", Json.str(f, "name", ""), "size", Json.num(f, "size", 0));
    }

    // Profiles.

    private Response list(Request q) throws IOException {
        List<Map<String, Object>> all = profiles().values();
        all.sort(Comparator.comparingLong(p -> Json.num(p, "id", 0)));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> p : all) {
            out.add(json(p));
        }
        return Response.apiResult(PROFILE_TYPE, out);
    }

    private static String normalType(String t) {
        String u = t == null ? "" : t.strip().toUpperCase(java.util.Locale.ROOT);
        return switch (u) {
            case ENROLLMENT, CONNECTION, TOOL -> u;
            case "" -> CONNECTION;
            default -> throw new HttpException(400, "type must be ENROLLMENT, CONNECTION or TOOL");
        };
    }

    private Response create(Request q) throws IOException {
        String name = q.param("name").strip();
        if (name.isEmpty() || name.length() > MAX_NAME_CHARS) {
            return Response.json(400, Json.map("error", "invalid profile name"));
        }
        synchronized (this) {
            if (byName(name) != null) {
                return Response.json(409, Json.map("error", "a profile with that name already exists"));
            }
            long next = 1;
            for (Map<String, Object> p : profiles().values()) {
                next = Math.max(next, Json.num(p, "id", 0) + 1);
            }
            String type = normalType(q.query("type", ""));
            List<String> groups = new ArrayList<>();
            for (String g : q.query.getOrDefault("group", List.of())) {
                groups.addAll(MissionRoutes.splitList(g));
            }
            Map<String, Object> p = Json.map("id", next, "name", name, "active", true, "type", type,
                    "applyOnEnrollment", type.equals(ENROLLMENT), "applyOnConnect", type.equals(CONNECTION),
                    "tool", q.query("tool", ""), "groups", groups, "directories", new ArrayList<>());
            save(p);
            return Response.apiResult(PROFILE_TYPE, json(p));
        }
    }

    private Response update(Request q) throws IOException {
        Map<String, Object> body;
        try {
            body = Json.parseObject(new String(q.body(1 << 20), StandardCharsets.UTF_8));
        } catch (Json.ParseException | ClassCastException e) {
            return Response.json(400, Json.map("error", "expected a JSON profile"));
        }
        synchronized (this) {
            Map<String, Object> p = load(q);
            String name = Json.str(body, "name", "").strip();
            if (!name.isEmpty()) {
                Map<String, Object> other = byName(name);
                if (other != null && Json.num(other, "id", 0) != Json.num(p, "id", 0)) {
                    return Response.json(409, Json.map("error", "a profile with that name already exists"));
                }
                if (name.length() > MAX_NAME_CHARS) {
                    return Response.json(400, Json.map("error", "invalid profile name"));
                }
                p.put("name", name);
            }
            for (String k : List.of("active", "applyOnEnrollment", "applyOnConnect")) {
                if (body.get(k) instanceof Boolean b) {
                    p.put(k, b);
                }
            }
            if (body.get("type") instanceof String t && !t.isBlank()) {
                p.put("type", normalType(t));
            }
            if (body.get("tool") instanceof String t) {
                p.put("tool", t);
            }
            if (body.get("groupNames") instanceof List<?>) {
                p.put("groups", Json.strings(body, "groupNames"));
            } else if (body.get("groups") instanceof List<?>) {
                p.put("groups", Json.strings(body, "groups"));
            }
            save(p);
            return Response.apiResult(PROFILE_TYPE, json(p));
        }
    }

    private Response delete(Request q) throws IOException {
        Map<String, Object> p = byName(q.param("name"));
        if (p == null) {
            p = profiles().get(q.param("name"));
        }
        if (p == null) {
            return Response.json(404, Json.map("error", "no such profile"));
        }
        for (Map<String, Object> f : filesOf(p)) {
            files().delete(Json.str(f, "uid", ""));
        }
        profiles().delete(id(p));
        return Response.empty(200);
    }

    // Files.

    private Response listFiles(Request q) throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> f : filesOf(load(q))) {
            out.add(fileJson(f));
        }
        return Response.apiResult(FILE_TYPE, out);
    }

    private Response addFile(Request q) throws IOException {
        Map<String, Object> p = load(q);
        String name = SyncRoutes.safeName(q.query("filename", ""));
        if (name.isEmpty()) {
            return Response.json(400, Json.map("error", "filename is required"));
        }
        Files.Stored st;
        try {
            st = files().put(q.bodyStream(), q.maxBody());
        } catch (Files.TooLargeException e) {
            return Response.json(413, Json.map("error", "upload larger than the server limit"));
        }
        Map<String, Object> rec;
        synchronized (this) {
            long fileId = 0;
            String oldHash = null;
            long max = 0;
            for (Map<String, Object> f : files().all()) {
                max = Math.max(max, Json.num(f, "fileId", 0));
                if (Json.num(f, "profileId", -1) == Json.num(p, "id", 0) && name.equals(Json.str(f, "name", ""))) {
                    fileId = Json.num(f, "fileId", 0);
                    oldHash = Json.str(f, "hash", "");
                }
            }
            if (fileId == 0) {
                fileId = max + 1;
            }
            rec = files().record(Json.map("uid", "f" + fileId, "fileId", fileId, "profileId", Json.num(p, "id", 0),
                    "name", name, "hash", st.hash(), "size", st.size(), "updated", Instant.now().toString()));
            if (oldHash != null && !oldHash.equals(st.hash())) {
                files().dropIfUnused(oldHash);
            }
            save(p);
        }
        return Response.apiResult(FILE_TYPE, fileJson(rec));
    }

    private Map<String, Object> loadFile(Request q, Map<String, Object> p) throws IOException {
        Map<String, Object> f = files().get("f" + q.param("id"));
        if (f == null || Json.num(f, "profileId", -1) != Json.num(p, "id", 0)) {
            throw new HttpException(404, "no such file in this profile");
        }
        return f;
    }

    private Response getFile(Request q) throws IOException {
        Map<String, Object> f = loadFile(q, load(q));
        String hash = Json.str(f, "hash", "");
        if (!files().exists(hash)) {
            return Response.json(404, Json.map("error", "file data missing"));
        }
        return Response.file(files().blob(hash), "application/octet-stream").attachment(Json.str(f, "name", "file"))
                .header("Content-Security-Policy", "sandbox; default-src 'none'");
    }

    private Response deleteFile(Request q) throws IOException {
        Map<String, Object> p = load(q);
        files().delete(Json.str(loadFile(q, p), "uid", ""));
        save(p);
        return Response.empty(200);
    }

    // Directories under the data folder's profiles directory.

    private static String cleanRel(String p) {
        String s = Path.of("/").resolve(p.replace('\\', '/').replaceAll("^/+", "")).normalize().toString();
        s = s.replace('\\', '/').replaceAll("^/+", "");
        return s.isEmpty() || s.startsWith("..") ? null : s;
    }

    private List<String> validDirectories() throws IOException {
        Path root = dirRoot();
        List<String> out = new ArrayList<>();
        try (Stream<Path> s = java.nio.file.Files.walk(root)) {
            s.filter(p ->
                            !p.equals(root)
                                    && java.nio.file.Files.isDirectory(p)
                                    && !java.nio.file.Files.isSymbolicLink(p))
                    .forEach(p -> out.add(root.relativize(p).toString().replace('\\', '/')));
        }
        out.sort(null);
        return out;
    }

    private Response clearDirectories(Request q) throws IOException {
        Map<String, Object> p = load(q);
        p.put("directories", new ArrayList<>());
        save(p);
        return Response.empty(200);
    }

    private Response setDirectories(Request q) throws IOException {
        Map<String, Object> p = load(q);
        List<String> valid = validDirectories();
        List<String> dirs = new ArrayList<>();
        for (String d : MissionRoutes.splitList(q.param("dirs"))) {
            String rel = cleanRel(d);
            if (rel == null || !valid.contains(rel)) {
                return Response.json(400, Json.map("error", "not a profile directory: " + d));
            }
            dirs.add(rel);
        }
        p.put("directories", dirs);
        save(p);
        return Response.apiResult("java.lang.String", dirs);
    }

    /** One file to put in a profile package, with when it last changed. */
    record Part(String name, byte[] data, Instant updated) {
    }

    private List<Part> parts(Map<String, Object> p) throws IOException {
        List<Part> out = new ArrayList<>();
        for (Map<String, Object> f : filesOf(p)) {
            String hash = Json.str(f, "hash", "");
            if (files().exists(hash)) {
                out.add(new Part(Json.str(f, "name", "file"), java.nio.file.Files.readAllBytes(files().blob(hash)),
                        CotEvent.time(Json.str(f, "updated", ""))));
            }
        }
        Path root = dirRoot().toRealPath();
        for (String d : Json.strings(p, "directories")) {
            String rel = cleanRel(d);
            if (rel == null) {
                continue;
            }
            Path base = root.resolve(rel);
            if (!java.nio.file.Files.isDirectory(base)) {
                continue;
            }
            try (Stream<Path> s = java.nio.file.Files.walk(base)) {
                for (Path f : s.filter(java.nio.file.Files::isRegularFile).toList()) {
                    if (!f.toRealPath().startsWith(root)) {
                        continue;
                    }
                    out.add(new Part(root.relativize(f).toString().replace('\\', '/'), java.nio.file.Files.readAllBytes(f),
                            java.nio.file.Files.getLastModifiedTime(f).toInstant()));
                }
            }
        }
        return out;
    }

    static boolean applies(Map<String, Object> p, Set<String> groups) {
        if (!Json.bool(p, "active", true)) {
            return false;
        }
        List<String> want = Json.strings(p, "groups");
        if (want.isEmpty()) {
            return true;
        }
        for (String g : want) {
            for (String have : groups) {
                if (have.equalsIgnoreCase(g)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Files from every active profile that applies to these groups, for enrollment, connect or a tool. */
    List<Packages.Entry> entriesFor(
            boolean enrollment, String tool, Set<String> groups, Instant cut) throws IOException {
        List<Packages.Entry> out = new ArrayList<>();
        for (Map<String, Object> p : profiles().values()) {
            if (!applies(p, groups)) {
                continue;
            }
            String type = Json.str(p, "type", CONNECTION);
            if (tool != null) {
                if (!type.equals(TOOL) || !Json.str(p, "tool", "").equalsIgnoreCase(tool)) {
                    continue;
                }
            } else if (type.equals(TOOL) || enrollment && !Json.bool(p, "applyOnEnrollment", false)
                    || !enrollment && !Json.bool(p, "applyOnConnect", false)) {
                continue;
            }
            Instant changed = CotEvent.time(Json.str(p, "updated", ""));
            for (Part part : parts(p)) {
                if (cut != null && part.updated().isBefore(cut) && changed.isBefore(cut)) {
                    continue;
                }
                out.add(new Packages.Entry(part.name(), part.data()));
            }
        }
        return out;
    }

    /** The device a profile is asked for, or an empty string when it belongs to someone else. */
    String profileDevice(Request q) {
        String uid = q.query("clientUid", "");
        String owner = api.deviceUser(uid);
        Identity caller = Api.who(q);
        boolean mayAsk = owner.isEmpty() || caller != null && (caller.admin() || caller.name().equalsIgnoreCase(owner));
        return mayAsk ? uid : "";
    }

    /** The groups a device sees, from its live connection or else from the signed-in account. */
    Set<String> clientGroups(Request q, String clientUid) {
        Client c = clientUid == null || clientUid.isEmpty() ? null : api.server.broker.byUid(clientUid);
        Identity caller = Api.who(q);
        boolean ownDevice = c != null && c.identity() != null && caller != null
                && (caller.admin() || c.identity().name().equalsIgnoreCase(caller.name()));
        Identity id = ownDevice ? c.identity() : caller;
        return id == null ? Set.of() : new LinkedHashSet<>(id.outGroups());
    }

    static Instant cutoff(Request q) {
        try {
            long n = Long.parseLong(q.query("syncSecago", "0").strip());
            return n > 0 ? Instant.now().minusSeconds(n) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static byte[] packageOf(String label, List<Packages.Entry> entries) throws IOException {
        List<Packages.Entry> all = new ArrayList<>();
        all.add(new Packages.Entry("MANIFEST/manifest.xml", Packages.manifest(CotEvent.newUid(), label, true,
                entries.stream().map(Packages.Entry::name).toList()).getBytes(StandardCharsets.UTF_8)));
        all.addAll(entries);
        return Packages.zip(all);
    }

    private Response toolPackage(Request q, boolean fileOnly) throws IOException {
        String tool = q.param("tool").strip();
        Set<String> want = new LinkedHashSet<>();
        for (String v : q.query.getOrDefault("relativePath", List.of())) {
            for (String p : MissionRoutes.splitList(v)) {
                String rel = cleanRel(p);
                if (rel != null) {
                    want.add(rel);
                }
            }
        }
        List<Packages.Entry> entries =
                new ArrayList<>(
                        entriesFor(
                                false, tool, clientGroups(q, q.query("clientUid", "")), cutoff(q)));
        entries.addAll(
                api.profileItems.entries(
                        false,
                        tool,
                        clientGroups(q, q.query("clientUid", "")),
                        profileDevice(q),
                        cutoff(q)));
        if (!want.isEmpty()) {
            entries.removeIf(e -> !want.contains(e.name()));
        }
        if (entries.isEmpty()) {
            return Response.empty(204);
        }
        String label = api.config().name + " " + tool + (fileOnly ? " files" : " profile");
        return Response.bytes(200, "application/zip", packageOf(label, entries)).attachment("profile.zip");
    }

    private byte[] profilePackage(Map<String, Object> p) throws IOException {
        List<Packages.Entry> entries = new ArrayList<>();
        for (Part part : parts(p)) {
            entries.add(new Packages.Entry(part.name(), part.data()));
        }
        if (entries.isEmpty()) {
            throw new HttpException(404, "the profile has no files");
        }
        return packageOf(Json.str(p, "name", "profile"), entries);
    }

    private Response missionPackage(Request q) throws IOException {
        Map<String, Object> p = load(q);
        String name = SyncRoutes.safeName(Json.str(p, "name", ""));
        return Response.bytes(200, "application/zip", profilePackage(p)).attachment((name.isEmpty() ? "profile" : name) + ".zip");
    }

    private Response send(Request q) throws IOException {
        Map<String, Object> p = load(q);
        List<String> to = new ArrayList<>();
        try {
            if (Json.parse(new String(q.body(1 << 20), StandardCharsets.UTF_8)) instanceof List<?> l) {
                for (Object o : l) {
                    if (o instanceof String s && !s.isBlank()) {
                        to.add(s.strip());
                    }
                }
            }
        } catch (Json.ParseException e) {
            to.clear();
        }
        if (to.isEmpty()) {
            return Response.json(400, Json.map("error", "expected a JSON list of client UIDs"));
        }
        String name = SyncRoutes.safeName(Json.str(p, "name", ""));
        pushPackage(api, q, (name.isEmpty() ? "profile" : name) + ".zip", Json.str(p, "name", ""), profilePackage(p),
                Json.strings(p, "groups"), to);
        return Response.empty(200);
    }

    /** Stores a package as a data package and sends a file share offer to each device by uid or callsign. */
    static void pushPackage(Api api, Request q, String fileName, String label, byte[] data, List<String> groups,
            List<String> to) throws IOException {
        Files.Stored st = api.server.files.put(data);
        Identity id = Api.who(q);
        String submitter = id == null || id.anonymous() ? api.config().name : id.name();
        api.server.files.record(Json.map("uid", st.hash(), "hash", st.hash(), "name", fileName,
                "mimeType", "application/zip", "size", st.size(), "keywords", List.of("missionpackage"),
                "tool", "public", "creatorUid", "JTAK-Server", "submitter", submitter,
                "groups", new ArrayList<>(groups), "package", true));
        CotEvent e = CotEvent.create(CotEvent.newUid(), "b-f-t-r", CotEvent.FILE_SHARE_STALE_SECONDS);
        e.how = "h-e";
        e.hae = 0;
        e.detail.add("fileshare").attr("filename", fileName)
                .attr("senderUrl", api.baseUrl(q) + "/Marti/sync/content?hash=" + st.hash())
                .attr("sizeInBytes", Long.toString(st.size())).attr("sha256", st.hash())
                .attr("senderUid", "JTAK-Server").attr("senderCallsign", api.config().name).attr("name", label);
        e.detail.add("ackrequest").attr("uid", CotEvent.newUid()).attr("ackrequested", "true").attr("tag", fileName);
        for (String t : to) {
            Client c = api.server.broker.byUid(t);
            if (c == null) {
                c = api.server.broker.byCallsign(t);
            }
            if (c != null) {
                c.send(Message.server(e));
            }
        }
    }
}
