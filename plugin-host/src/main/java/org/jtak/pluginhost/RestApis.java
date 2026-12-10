package org.jtak.pluginhost;

import com.bbn.marti.maplayer.model.MapLayer;
import com.bbn.marti.remote.sync.MissionContent;
import com.bbn.marti.sync.Metadata;
import com.bbn.marti.sync.model.LogEntry;
import com.bbn.marti.sync.model.Mission;
import com.bbn.marti.sync.model.MissionRole;
import com.bbn.marti.sync.model.Resource;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jtak.util.Json;
import tak.server.plugins.PluginCoreConfigApi;
import tak.server.plugins.PluginDataFeed;
import tak.server.plugins.PluginDataFeedApi;
import tak.server.plugins.PluginFileApi;
import tak.server.plugins.PluginMissionApi;
import tak.server.plugins.PredicateDataFeed;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

/** The file, data feed, mission and TLS APIs, answered through JTAK's Marti REST API. */
public final class RestApis implements PluginFileApi, PluginDataFeedApi, PluginMissionApi, PluginCoreConfigApi {
    private static final ObjectMapper MAPPER =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final Jtak jtak;

    public RestApis(Jtak jtak) {
        this.jtak = jtak;
    }

    private Object json(String method, String path) throws IOException {
        byte[] b = jtak.ok(method, path, null, null);
        return b.length == 0 ? null : Json.parse(new String(b, StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> data(Object o) {
        Object d = o instanceof Map<?, ?> m && m.containsKey("data") ? m.get("data") : o;
        if (d instanceof List<?> l) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object x : l) {
                if (x instanceof Map<?, ?>) {
                    out.add((Map<String, Object>) x);
                }
            }
            return out;
        }
        return d instanceof Map<?, ?> m ? List.of((Map<String, Object>) m) : List.of();
    }

    // Files.

    static Metadata metadata(Map<String, Object> m) {
        Metadata md = new Metadata();
        md.set(Metadata.Field.Hash, first(m, "Hash", "hash"));
        md.set(Metadata.Field.UID, first(m, "UID", "uid"));
        md.set(Metadata.Field.Name, first(m, "Name", "name", "filename"));
        md.set(Metadata.Field.MIMEType, first(m, "MIMEType", "mimeType"));
        md.set(Metadata.Field.SubmissionUser, first(m, "SubmissionUser", "submitter"));
        md.set(Metadata.Field.SubmissionDateTime, first(m, "SubmissionDateTime", "submissionTime"));
        md.set(Metadata.Field.CreatorUid, first(m, "CreatorUid", "creatorUid"));
        md.set(Metadata.Field.Tool, first(m, "Tool", "tool"));
        md.set(Metadata.Field.Size, first(m, "Size", "size"));
        Object kw = m.containsKey("Keywords") ? m.get("Keywords") : m.get("keywords");
        if (kw instanceof List<?> l && !l.isEmpty()) {
            md.set(Metadata.Field.Keywords, l.stream().map(String::valueOf).toArray(String[]::new));
        }
        Object g = m.get("groups");
        if (g instanceof List<?> l && !l.isEmpty()) {
            md.set(Metadata.Field.Groups, l.stream().map(String::valueOf).toArray(String[]::new));
        }
        return md;
    }

    private static String first(Map<String, Object> m, String... keys) {
        for (String k : keys) {
            Object v = m.get(k);
            if (v instanceof List<?> l && !l.isEmpty()) {
                v = l.getFirst();
            }
            if (v != null && !String.valueOf(v).isEmpty()) {
                return v instanceof Double d && d == Math.rint(d) ? String.valueOf(d.longValue()) : String.valueOf(v);
            }
        }
        return null;
    }

    @Override
    public Metadata newFile(Metadata metadata, InputStream in) throws Exception {
        StringBuilder q = new StringBuilder("/Marti/sync/upload?name=").append(Jtak.enc(metadata.getFirstSafely(Metadata.Field.Name)));
        for (Metadata.Field f : List.of(Metadata.Field.CreatorUid, Metadata.Field.Tool)) {
            String v = metadata.getFirst(f);
            if (v != null) {
                q.append('&').append(f == Metadata.Field.CreatorUid ? "creatorUid" : "tool").append('=').append(Jtak.enc(v));
            }
        }
        String[] kw = metadata.getKeywords();
        if (kw != null && kw.length > 0) {
            q.append("&keywords=").append(Jtak.enc(String.join(",", kw)));
        }
        String type = metadata.getFirst(Metadata.Field.MIMEType);
        Object r = Json.parse(new String(jtak.ok("POST", q.toString(), type == null ? "application/octet-stream" : type, in.readAllBytes()),
                StandardCharsets.UTF_8));
        List<Map<String, Object>> d = data(r);
        return d.isEmpty() ? metadata : metadata(d.getFirst());
    }

    @Override
    public List<Metadata> getMetadataByHash(String hash) throws Exception {
        List<Metadata> out = new ArrayList<>();
        for (Map<String, Object> m : data(json("GET", "/Marti/sync/" + Jtak.enc(hash) + "/metadata"))) {
            out.add(metadata(m));
        }
        return out;
    }

    @Override
    public boolean updateMetadata(String hash, String field, String value) throws Exception {
        return jtak.call("PUT", "/Marti/api/sync/metadata/" + Jtak.enc(hash) + "/" + Jtak.enc(field), "text/plain",
                value.getBytes(StandardCharsets.UTF_8)).statusCode() / 100 == 2;
    }

    @Override
    public void deleteFile(String hash) throws Exception {
        jtak.ok("DELETE", "/Marti/api/files/" + Jtak.enc(hash), null, null);
    }

    @Override
    public SortedMap<String, List<Metadata>> search(
            Double minAlt,
            Double maxAlt,
            Map<Metadata.Field, String> constraints,
            Double[] lats,
            Double[] lons,
            Timestamp min,
            Timestamp max,
            Boolean latestOnly,
            String missionName,
            String tool)
            throws Exception {
        StringBuilder q = new StringBuilder("/Marti/sync/search?");
        if (constraints != null) {
            for (Map.Entry<Metadata.Field, String> e : constraints.entrySet()) {
                q.append(Jtak.enc(e.getKey().name().toLowerCase()))
                        .append('=')
                        .append(Jtak.enc(e.getValue()))
                        .append('&');
            }
        }
        if (tool != null) {
            q.append("tool=").append(Jtak.enc(tool)).append('&');
        }
        if (missionName != null) {
            q.append("mission=").append(Jtak.enc(missionName)).append('&');
        }
        SortedMap<String, List<Metadata>> out = new TreeMap<>();
        Object r = json("GET", q.toString());
        List<Map<String, Object>> rows =
                r instanceof Map<?, ?> m && m.get("results") instanceof List<?>
                        ? data(Json.map("data", m.get("results")))
                        : data(r);
        for (Map<String, Object> m : rows) {
            Metadata md = metadata(m);
            out.computeIfAbsent(String.valueOf(md.getUid()), k -> new ArrayList<>()).add(md);
        }
        return out;
    }

    @Override
    public InputStream readFileContent(String hash) throws Exception {
        return new ByteArrayInputStream(jtak.ok("GET", "/Marti/sync/content?hash=" + Jtak.enc(hash), null, null));
    }

    // Data feeds.

    @Override
    public PluginDataFeed create(
            String uuid,
            String name,
            List<String> tags,
            boolean archive,
            boolean sync,
            List<String> groups,
            boolean federated,
            boolean binaryPayloadWebsocketOnly) {
        Map<String, Object> body = Json.map("uuid", uuid, "name", name, "type", "Plugin", "tags", tags == null ? List.of() : tags,
                "archive", archive, "sync", sync, "filterGroups", groups == null ? List.of() : groups, "federated", federated,
                "binaryPayloadWebsocketOnly", binaryPayloadWebsocketOnly);
        try {
            jtak.ok("POST", "/Marti/api/datafeeds", "application/json", Json.write(body).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
        return new PluginDataFeed(uuid, name, tags, archive, sync, groups, federated, binaryPayloadWebsocketOnly);
    }

    @Override
    public PluginDataFeed create(
            String uuid,
            String name,
            List<String> tags,
            boolean archive,
            boolean sync,
            List<String> groups,
            boolean federated) {
        return create(uuid, name, tags, archive, sync, groups, federated, false);
    }

    @Override
    public PluginDataFeed create(
            String uuid,
            String name,
            List<String> tags,
            boolean archive,
            boolean sync,
            List<String> groups) {
        return create(uuid, name, tags, archive, sync, groups, false, false);
    }

    @Override
    public PluginDataFeed create(String uuid, String name, List<String> tags, boolean archive, boolean sync) {
        return create(uuid, name, tags, archive, sync, null, false, false);
    }

    @Override
    public PluginDataFeed create(String uuid, String name, List<String> tags) {
        return create(uuid, name, tags, false, false, null, false, false);
    }

    @Override
    public PredicateDataFeed createPredicateFeed(String uuid, String name, List<String> tags) {
        Map<String, Object> body = Json.map("uuid", uuid, "name", name, "type", "Predicate", "tags", tags == null ? List.of() : tags);
        try {
            jtak.ok("POST", "/Marti/api/datafeeds/predicate", "application/json", Json.write(body).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
        PredicateDataFeed f = new PredicateDataFeed();
        f.setUuid(uuid);
        f.setName(name);
        f.setTags(tags);
        return f;
    }

    @Override
    public void delete(String uuid, List<String> groups) {
        for (PluginDataFeed f : getAllPluginDataFeeds()) {
            if (f.getUuid().equals(uuid)) {
                try {
                    jtak.ok("DELETE", "/Marti/api/datafeeds/" + Jtak.enc(f.getName()), null, null);
                } catch (IOException e) {
                    throw new IllegalStateException(e.getMessage(), e);
                }
            }
        }
    }

    @Override
    public Collection<PluginDataFeed> getAllPluginDataFeeds() {
        List<PluginDataFeed> out = new ArrayList<>();
        try {
            for (Map<String, Object> m : data(json("GET", "/Marti/api/datafeeds"))) {
                if ("Plugin".equalsIgnoreCase(Json.str(m, "type", ""))) {
                    out.add(new PluginDataFeed(Json.str(m, "uuid", ""), Json.str(m, "name", ""), Json.strings(m, "tags"),
                            Json.bool(m, "archive", false), Json.bool(m, "sync", false), Json.strings(m, "filterGroups"),
                            Json.bool(m, "federated", false), Json.bool(m, "binaryPayloadWebsocketOnly", false)));
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
        return out;
    }

    // Missions.

    static Mission mission(Map<String, Object> m) {
        Map<String, Object> plain = new java.util.LinkedHashMap<>(m);
        for (String k : List.of("contents", "uids", "logs", "keywords", "groups", "defaultRole", "ownerRole", "externalData", "feeds",
                "mapLayers", "children", "parent", "missionChanges", "createTime", "lastEdited", "expiration", "passwordProtected", "inviteOnly")) {
            plain.remove(k);
        }
        Mission x = MAPPER.convertValue(plain, Mission.class);
        x.setCreateTime(date(Json.str(m, "createTime", "")));
        x.setLastEdited(date(Json.str(m, "lastEdited", "")));
        long exp = Json.num(m, "expiration", -1);
        x.setExpiration(exp < 0 ? null : exp);
        x.setInviteOnly(Json.bool(m, "inviteOnly", false));
        x.setKeywords(new TreeSet<>(Json.strings(m, "keywords")));
        x.setGroups(new TreeSet<>(Json.strings(m, "groups")));
        Set<String> uids = new TreeSet<>();
        for (Map<String, Object> u : Json.objects(m, "uids")) {
            uids.add(Json.str(u, "data", ""));
        }
        x.setUids(uids);
        Set<Resource> contents = new TreeSet<>();
        for (Map<String, Object> c : Json.objects(m, "contents")) {
            Map<String, Object> d = Json.obj(c, "data");
            Resource r = new Resource(Json.str(d, "hash", ""));
            r.setName(Json.str(d, "name", ""));
            r.setFilename(Json.str(d, "name", ""));
            r.setUid(Json.str(d, "uid", ""));
            r.setMimeType(Json.str(d, "mimeType", ""));
            r.setSubmitter(Json.str(d, "submitter", ""));
            r.setCreatorUid(Json.str(d, "creatorUid", ""));
            r.setSize(Json.num(d, "size", 0));
            r.setKeywords(new ArrayList<>(Json.strings(d, "keywords")));
            r.setSubmissionTime(date(Json.str(d, "submissionTime", "")));
            contents.add(r);
        }
        x.setContents(contents);
        List<LogEntry> logs = new ArrayList<>();
        for (Map<String, Object> l : Json.objects(m, "logs")) {
            LogEntry e = new LogEntry(Json.str(l, "content", ""), Json.str(l, "creatorUid", ""), date(Json.str(l, "dtg", "")));
            e.setId(Json.str(l, "id", ""));
            logs.add(e);
        }
        x.setLogs(logs);
        Map<String, Object> role = Json.obj(m, "defaultRole");
        String rt = Json.str(role, "type", "");
        if (!rt.isEmpty()) {
            try {
                x.setDefaultRole(new MissionRole(rt));
            } catch (IllegalArgumentException e) {
                x.setDefaultRole(null);
            }
        }
        if (Json.bool(m, "passwordProtected", false)) {
            x.setPasswordHash("set");
        }
        return x;
    }

    static Date date(String s) {
        try {
            return s.isEmpty() ? null : Date.from(java.time.Instant.parse(s));
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    private static String mpath(String name) {
        return "/Marti/api/missions/" + Jtak.enc(name);
    }

    private Mission one(String method, String path) throws IOException {
        List<Map<String, Object>> d = data(json(method, path));
        return d.isEmpty() ? null : mission(d.getFirst());
    }

    @Override
    public List<Mission> getAllMissions(boolean passwordProtected, boolean defaultRole, String tool) throws Exception {
        List<Mission> out = new ArrayList<>();
        String q = "/Marti/api/missions?passwordProtected=" + passwordProtected + "&defaultRole=" + defaultRole
                + (tool == null ? "" : "&tool=" + Jtak.enc(tool));
        for (Map<String, Object> m : data(json("GET", q))) {
            out.add(mission(m));
        }
        return out;
    }

    @Override
    public Mission readMission(
            String name, boolean changes, boolean logs, Long secago, Date start, Date end)
            throws Exception {
        StringBuilder q = new StringBuilder(mpath(name)).append("?changes=").append(changes).append("&logs=").append(logs);
        if (secago != null) {
            q.append("&secago=").append(secago);
        }
        if (start != null) {
            q.append("&start=").append(Jtak.enc(start.toInstant().toString()));
        }
        if (end != null) {
            q.append("&end=").append(Jtak.enc(end.toInstant().toString()));
        }
        return one("GET", q.toString());
    }

    @Override
    public Mission createMission(
            String name,
            String creatorUid,
            String[] groupNames,
            String description,
            String chatRoom,
            String baseLayer,
            String bbox,
            List<String> boundingPolygon,
            String path,
            String classification,
            String tool,
            String password,
            String role,
            Long expiration,
            byte[] missionPackage)
            throws Exception {
        return createMission(
                name,
                creatorUid,
                groupNames,
                description,
                chatRoom,
                baseLayer,
                bbox,
                boundingPolygon,
                path,
                classification,
                tool,
                password,
                role,
                expiration,
                null,
                missionPackage);
    }

    @Override
    public Mission createMission(
            String name,
            String creatorUid,
            String[] groupNames,
            String description,
            String chatRoom,
            String baseLayer,
            String bbox,
            List<String> boundingPolygon,
            String path,
            String classification,
            String tool,
            String password,
            String role,
            Long expiration,
            Boolean inviteOnly,
            byte[] missionPackage)
            throws Exception {
        StringBuilder q = new StringBuilder(mpath(name)).append('?');
        param(q, "creatorUid", creatorUid);
        if (groupNames != null) {
            for (String g : groupNames) {
                param(q, "group", g);
            }
        }
        param(q, "description", description);
        param(q, "chatRoom", chatRoom);
        param(q, "baseLayer", baseLayer);
        param(q, "bbox", bbox);
        if (boundingPolygon != null) {
            for (String p : boundingPolygon) {
                param(q, "boundingPolygon", p);
            }
        }
        param(q, "path", path);
        param(q, "classification", classification);
        param(q, "tool", tool);
        param(q, "password", password);
        param(q, "defaultRole", role);
        param(q, "expiration", expiration == null ? null : String.valueOf(expiration));
        param(q, "inviteOnly", inviteOnly == null ? null : String.valueOf(inviteOnly));
        byte[] body = missionPackage;
        List<Map<String, Object>> d = data(Json.parse(new String(jtak.ok("PUT", q.toString(),
                body == null ? null : "application/octet-stream", body), StandardCharsets.UTF_8)));
        return d.isEmpty() ? null : mission(d.getFirst());
    }

    private static void param(StringBuilder q, String k, String v) {
        if (v != null && !v.isEmpty()) {
            q.append(k).append('=').append(Jtak.enc(v)).append('&');
        }
    }

    @Override
    public Mission deleteMission(String name, String creatorUid, boolean deepDelete) throws Exception {
        return one("DELETE", mpath(name) + "?creatorUid=" + Jtak.enc(creatorUid == null ? "" : creatorUid) + "&deepDelete=" + deepDelete);
    }

    @Override
    public Mission addMissionContent(String name, MissionContent content, String creatorUid) throws Exception {
        String body = Json.write(Json.map("hashes", content.getHashes(), "uids", content.getUids()));
        List<Map<String, Object>> d =
                data(
                        Json.parse(
                                new String(
                                        jtak.ok(
                                                "PUT",
                                                mpath(name)
                                                        + "/contents?creatorUid="
                                                        + Jtak.enc(
                                                                creatorUid == null
                                                                        ? ""
                                                                        : creatorUid),
                                                "application/json",
                                                body.getBytes(StandardCharsets.UTF_8)),
                                        StandardCharsets.UTF_8)));
        return d.isEmpty() ? null : mission(d.getFirst());
    }

    @Override
    public Mission removeMissionContent(String name, String hash, String uid, String creatorUid) throws Exception {
        StringBuilder q = new StringBuilder(mpath(name)).append("/contents?");
        param(q, "hash", hash);
        param(q, "uid", uid);
        param(q, "creatorUid", creatorUid);
        return one("DELETE", q.toString());
    }

    @Override
    public Mission clearKeywords(String name, String creatorUid) {
        return quiet(() -> one("DELETE", mpath(name) + "/keywords?creatorUid=" + Jtak.enc(creatorUid == null ? "" : creatorUid)));
    }

    @Override
    public Mission setKeywords(String name, List<String> keywords, String creatorUid) {
        return quiet(() -> {
            byte[] body = Json.write(keywords).getBytes(StandardCharsets.UTF_8);
            List<Map<String, Object>> d = data(Json.parse(new String(jtak.ok("PUT", mpath(name) + "/keywords?creatorUid="
                    + Jtak.enc(creatorUid == null ? "" : creatorUid), "application/json", body), StandardCharsets.UTF_8)));
            return d.isEmpty() ? null : mission(d.getFirst());
        });
    }

    @Override
    public Mission removeKeyword(String name, String keyword, String creatorUid) {
        return quiet(() ->
                one(
                        "DELETE",
                        mpath(name)
                                + "/keywords/"
                                + Jtak.enc(keyword)
                                + "?creatorUid="
                                + Jtak.enc(creatorUid == null ? "" : creatorUid)));
    }

    @Override
    public void setParent(String childName, String parentName) throws Exception {
        jtak.ok("PUT", mpath(childName) + "/parent/" + Jtak.enc(parentName), null, null);
    }

    @Override
    public void clearParent(String childName) throws Exception {
        jtak.ok("DELETE", mpath(childName) + "/parent", null, null);
    }

    @Override
    public Set<Mission> getChildren(String parentName) throws Exception {
        Set<Mission> out = new LinkedHashSet<>();
        for (Map<String, Object> m : data(json("GET", mpath(parentName) + "/children"))) {
            out.add(mission(m));
        }
        return out;
    }

    @Override
    public Mission getParent(String childName) throws Exception {
        return one("GET", mpath(childName) + "/parent");
    }

    @Override
    public void addFeed(
            String missionName,
            String creatorUid,
            String dataFeedUid,
            String filterBbox,
            List<String> filterCotTypes,
            String filterCallsign) {
        quiet(() -> {
            StringBuilder q = new StringBuilder(mpath(missionName)).append("/feed?");
            param(q, "creatorUid", creatorUid);
            param(q, "dataFeedUid", dataFeedUid);
            param(q, "filterBbox", filterBbox);
            param(q, "filterCallsign", filterCallsign);
            if (filterCotTypes != null) {
                for (String t : filterCotTypes) {
                    param(q, "filterCotTypes", t);
                }
            }
            jtak.ok("POST", q.toString(), null, null);
            return null;
        });
    }

    @Override
    public void removeFeed(String missionName, String feedUid, String creatorUid) {
        quiet(() -> {
            jtak.ok(
                    "DELETE",
                    mpath(missionName)
                            + "/feed/"
                            + Jtak.enc(feedUid)
                            + "?creatorUid="
                            + Jtak.enc(creatorUid == null ? "" : creatorUid),
                    null,
                    null);
            return null;
        });
    }

    @Override
    public MapLayer createMapLayer(String missionName, String creatorUid, MapLayer layer) throws Exception {
        return layer(jtak.ok("POST", mpath(missionName) + "/maplayers?creatorUid=" + Jtak.enc(creatorUid == null ? "" : creatorUid),
                "application/json", MAPPER.writeValueAsBytes(layer)));
    }

    @Override
    public void deleteMapLayer(String missionName, String creatorUid, String uid) throws Exception {
        jtak.ok(
                "DELETE",
                mpath(missionName)
                        + "/maplayers/"
                        + Jtak.enc(uid)
                        + "?creatorUid="
                        + Jtak.enc(creatorUid == null ? "" : creatorUid),
                null,
                null);
    }

    @Override
    public MapLayer updateMapLayer(String missionName, String creatorUid, MapLayer layer) throws Exception {
        return layer(jtak.ok("PUT", mpath(missionName) + "/maplayers?creatorUid=" + Jtak.enc(creatorUid == null ? "" : creatorUid),
                "application/json", MAPPER.writeValueAsBytes(layer)));
    }

    private static MapLayer layer(byte[] body) throws IOException {
        List<Map<String, Object>> d = data(Json.parse(new String(body, StandardCharsets.UTF_8)));
        return d.isEmpty() ? null : MAPPER.convertValue(d.getFirst(), MapLayer.class);
    }

    /** A call whose interface method cannot throw checked exceptions. */
    private interface Call<T> {
        T run() throws Exception;
    }

    private static <T> T quiet(Call<T> c) {
        try {
            return c.run();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    // TLS settings.

    @Override
    public Security getSecurity() {
        return new Security(new Tls("PKCS12", "", "", "PEM", System.getenv().getOrDefault("JTAK_CA", ""), "", "TLSv1.2", "SunX509"));
    }

    @Override
    public Security getFederationSecurity() {
        return getSecurity();
    }
}
