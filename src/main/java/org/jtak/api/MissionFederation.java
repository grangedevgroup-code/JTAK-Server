package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Message;
import org.jtak.core.Missions;
import org.jtak.cot.CotEvent;
import org.jtak.fed.FigProto;
import org.jtak.fed.Rol;
import org.jtak.store.Files;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;

/** Sends mission, file and data package changes to v2 federates as ROL programs and applies theirs. */
final class MissionFederation implements Rol.App {
    private static final Logger LOG = Logger.getLogger(MissionFederation.class.getName());
    private static final DateTimeFormatter ROL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC);
    private static final long MAX_PAYLOAD_BYTES = (8L << 20) - (64 << 10);
    private static final List<String> ROLE_ORDER = List.of(Missions.OWNER, Missions.SUBSCRIBER, Missions.READONLY);

    private final Api api;
    private final MissionRoutes routes;

    MissionFederation(Api api, MissionRoutes routes) {
        this.api = api;
        this.routes = routes;
    }

    private Rol rol() {
        return api.server.federation.rol();
    }

    private Missions ms() {
        return api.server.missions;
    }

    private Files files() {
        return api.server.files;
    }

    private static String tool(Map<String, Object> m) {
        String t = Json.str(m, "tool", "");
        return t.isEmpty() ? "public" : t;
    }

    /** Whether a mission's changes go to federates. */
    boolean federates(Map<String, Object> m) {
        return m != null && rol().missionsOn() && tool(m).equals("public");
    }

    private static List<String> groups(Map<String, Object> m) {
        return Json.strings(m, "groups");
    }

    static String rolTime(String iso) {
        Instant t = iso == null || iso.isEmpty() ? null : CotEvent.time(iso);
        return t == null ? "" : ROL_TIME.format(t);
    }

    private static String isoOf(String rolTime) {
        Instant t = rolTime == null || rolTime.isEmpty() ? null : CotEvent.time(rolTime);
        return t == null ? "" : t.toString();
    }

    // Programs this server sends.

    private static Map<String, Object> meta(Map<String, Object> m) {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("type", "MissionMetadata");
        md.put("name", MissionRoutes.name(m));
        md.put("creatorUid", Json.str(m, "creatorUid", ""));
        md.put("description", Json.str(m, "description", ""));
        md.put("chatRoom", Json.str(m, "chatRoom", ""));
        md.put("tool", tool(m));
        md.put("boundingPolygon", "");
        md.put("bbox", Json.str(m, "bbox", ""));
        md.put("passwordHash", "");
        md.put("path", Json.str(m, "path", ""));
        md.put("classification", Json.str(m, "classification", ""));
        md.put("baseLayer", Json.str(m, "baseLayer", ""));
        md.put("parentMissionId", 0);
        int role = ROLE_ORDER.indexOf(Json.str(m, "defaultRole", ""));
        md.put("defaultRoleId", role < 0 ? 0 : role + 1);
        md.put("expiration", Json.num(m, "expiration", -1));
        md.put("inviteOnly", Json.bool(m, "inviteOnly", false));
        md.put("guid", Json.str(m, "guid", ""));
        return md;
    }

    private Rol.Program resource(Map<String, Object> res, List<String> groups, boolean withContent) {
        Map<String, Object> rr = new LinkedHashMap<>();
        rr.put("id", 0);
        rr.put("filename", Json.str(res, "name", ""));
        rr.put("keywords", Json.strings(res, "keywords"));
        rr.put("mimeType", Json.str(res, "mimeType", ""));
        rr.put("name", Json.str(res, "name", ""));
        String sub = rolTime(Json.str(res, "submitted", ""));
        if (!sub.isEmpty()) {
            rr.put("submissionTime", sub);
        }
        rr.put("submitter", Json.str(res, "submitter", ""));
        rr.put("uid", Json.str(res, "uid", ""));
        rr.put("creatorUid", Json.str(res, "creatorUid", ""));
        rr.put("hash", Json.str(res, "hash", ""));
        rr.put("size", Json.num(res, "size", 0));
        if (!Json.str(res, "tool", "").isEmpty()) {
            rr.put("tool", Json.str(res, "tool", ""));
        }
        rr.put("expiration", Json.num(res, "expiration", -1));
        if (res.containsKey("lat") && res.containsKey("lon")) {
            rr.put("latitude", Json.dbl(res, "lat", 0));
            rr.put("longitude", Json.dbl(res, "lon", 0));
            rr.put("altitude", Json.dbl(res, "alt", 0));
        }
        Rol.Program p = new Rol.Program("create", "resource", rr, groups);
        if (withContent) {
            byte[] data = read(Json.str(res, "hash", ""));
            if (data != null) {
                p = p.withPayload(List.of(new FigProto.Blob(1, data, Json.str(res, "name", ""))));
            }
        }
        return p;
    }

    private byte[] read(String hash) {
        if (!Files.validHash(hash) || !files().exists(hash)) {
            return null;
        }
        try {
            if (java.nio.file.Files.size(files().blob(hash)) > MAX_PAYLOAD_BYTES) {
                return null;
            }
            return java.nio.file.Files.readAllBytes(files().blob(hash));
        } catch (IOException e) {
            // A file that cannot be read is not sent to the federate.
            return null;
        }
    }

    private static Rol.Program contentUpdate(Map<String, Object> m, String change, String creator, List<String> hashes,
            List<String> uids) {
        Map<String, Object> mud = new LinkedHashMap<>();
        mud.put("content", Json.map("hashes", hashes, "uids", uids));
        mud.put("creatorUid", creator == null ? "" : creator);
        mud.put("changeType", change);
        mud.put("missionName", MissionRoutes.name(m));
        mud.put("missionCreatorUid", Json.str(m, "creatorUid", ""));
        mud.put("missionChatRoom", Json.str(m, "chatRoom", ""));
        mud.put("missionTool", tool(m));
        mud.put("missionDescription", Json.str(m, "description", ""));
        mud.put("date", System.currentTimeMillis());
        return new Rol.Program("update", "mission", mud, groups(m));
    }

    private static Rol.Program logProgram(Map<String, Object> m, Map<String, Object> l, String kind) {
        Map<String, Object> le = new LinkedHashMap<>();
        le.put("id", Json.str(l, "id", ""));
        le.put("content", Json.str(l, "content", ""));
        le.put("creatorUid", Json.str(l, "creatorUid", ""));
        le.put("missionNames", List.of(MissionRoutes.name(m)));
        for (String[] f : new String[][] {{"servertime", "servertime"}, {"dtg", "dtg"}, {"created", "created"}}) {
            String t = rolTime(Json.str(l, f[0], ""));
            if (!t.isEmpty()) {
                le.put(f[1], t);
            }
        }
        le.put("contentHashes", Json.strings(l, "contentHashes"));
        le.put("keywords", Json.strings(l, "keywords"));
        Instant created = CotEvent.time(Json.str(l, "created", ""));
        Map<String, Object> lu = new LinkedHashMap<>();
        lu.put("id", Json.str(l, "id", ""));
        lu.put("logEntry", le);
        if (created != null) {
            lu.put("created", created.toEpochMilli());
        }
        lu.put("missionUpdateDetailsForLogEntryType", kind);
        return new Rol.Program("update", "mission", lu, groups(m));
    }

    private Rol.Program feedProgram(Map<String, Object> m, Map<String, Object> mf, String op) {
        Map<String, Object> def = api.server.inputs.find(Json.str(mf, "dataFeedUid", ""), true);
        if (def == null) {
            return null;
        }
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("type", "DataFeedMetadata");
        md.put("missionName", MissionRoutes.name(m));
        md.put("missionFeedUid", Json.str(mf, "uid", ""));
        md.put("dataFeedUid", Json.str(mf, "dataFeedUid", ""));
        md.put("filterPolygon", Json.str(mf, "filterPolygon", ""));
        md.put("filterCotTypes", Json.strings(mf, "filterCotTypes"));
        md.put("filterCallsign", Json.str(mf, "filterCallsign", ""));
        md.put("archive", Json.bool(def, "archive", true));
        md.put("sync", Json.bool(def, "sync", true));
        md.put("enableLatestSA", true);
        md.put("archiveOnly", Json.bool(def, "archiveOnly", false));
        md.put("feedName", Json.str(def, "name", ""));
        String auth = Json.str(def, "authType", Json.str(def, "auth", ""));
        if (!auth.isEmpty()) {
            md.put("authType", auth);
        }
        md.put("syncCacheRetentionSeconds", Json.num(def, "syncCacheRetentionSeconds", 3600));
        md.put("tags", Json.strings(def, "tags"));
        return new Rol.Program(op, "data_feed", md, groups(m));
    }

    private static Rol.Program layerProgram(Map<String, Object> m, Map<String, Object> l, String creator, String kind) {
        Map<String, Object> mu = new LinkedHashMap<>();
        mu.put("missionName", MissionRoutes.name(m));
        mu.put("creatorUid", creator == null ? "" : creator);
        mu.put("mission", Json.map("name", MissionRoutes.name(m)));
        mu.put("mapLayer", l);
        mu.put("type", kind);
        return new Rol.Program("update", "mission", mu, groups(m));
    }

    private static Rol.Program parentProgram(Map<String, Object> m) {
        return new Rol.Program("assign", "mission", Json.map("missionName", MissionRoutes.name(m),
                "parentMissionName", Json.str(m, "parent", "")), groups(m));
    }

    void created(Map<String, Object> m) {
        if (federates(m)) {
            rol().broadcast(new Rol.Program("create", "mission", meta(m), groups(m)));
        }
    }

    void deleted(Map<String, Object> m, String creator) {
        if (federates(m)) {
            Map<String, Object> md = Json.map("type", "MissionMetadata", "name", MissionRoutes.name(m),
                    "creatorUid", creator == null ? "" : creator, "tool", tool(m));
            rol().broadcast(new Rol.Program("delete", "mission", md, groups(m)));
        }
    }

    void changed(Map<String, Object> m, String type, String creator, Map<String, Object> res, Map<String, Object> it) {
        if (!federates(m) || !type.equals("ADD_CONTENT") && !type.equals("REMOVE_CONTENT")) {
            return;
        }
        List<String> hashes = new ArrayList<>();
        List<String> uids = new ArrayList<>();
        if (res != null) {
            if (type.equals("ADD_CONTENT")) {
                rol().broadcast(resource(res, groups(m), true));
            }
            hashes.add(Json.str(res, "hash", ""));
        }
        if (it != null) {
            uids.add(Json.str(it, "uid", ""));
        }
        rol().broadcast(contentUpdate(m, type, creator, hashes, uids));
    }

    void log(Map<String, Object> m, Map<String, Object> l, boolean deleted) {
        if (federates(m)) {
            rol().broadcast(logProgram(m, l, deleted ? "DELETE_LOG_ENTRY" : "ADD_UPDATE_LOG_ENTRY"));
        }
    }

    void parent(Map<String, Object> m) {
        if (federates(m)) {
            rol().broadcast(parentProgram(m));
        }
    }

    void expiration(Map<String, Object> m) {
        if (federates(m)) {
            rol().broadcast(new Rol.Program("assign", "mission", Json.map("missionName", MissionRoutes.name(m),
                    "missionExpiration", Json.num(m, "expiration", -1)), groups(m)));
        }
    }

    void feed(Map<String, Object> m, Map<String, Object> mf, String op) {
        if (federates(m) && rol().feedsOn()) {
            Rol.Program p = feedProgram(m, mf, op);
            if (p != null) {
                rol().broadcast(p);
            }
        }
    }

    void mapLayer(Map<String, Object> m, Map<String, Object> l, String creator, String kind) {
        if (federates(m)) {
            rol().broadcast(layerProgram(m, l, creator, kind));
        }
    }

    @Override
    public void snapshot(Rol.Target t) {
        for (Map<String, Object> m : ms().all()) {
            if (!federates(m) || !t.node().isEmpty() && t.node().equals(Json.str(m, "origin", ""))) {
                continue;
            }
            List<String> g = groups(m);
            if (!t.push(new Rol.Program("create", "mission", meta(m), g))) {
                return;
            }
            List<String> hashes = new ArrayList<>();
            List<String> uids = new ArrayList<>();
            for (Map<String, Object> c : Missions.list(m, "contents")) {
                Map<String, Object> res = files().get(Json.str(c, "uid", ""));
                if (res != null) {
                    if (!t.push(resource(res, g, true))) {
                        return;
                    }
                    hashes.add(Json.str(res, "hash", ""));
                }
            }
            for (Map<String, Object> it : Missions.list(m, "items")) {
                uids.add(Json.str(it, "uid", ""));
            }
            if (hashes.size() + uids.size() > 0 && !t.push(contentUpdate(m, "ADD_CONTENT", Json.str(m, "creatorUid", ""), hashes, uids))) {
                return;
            }
            for (Map<String, Object> l : Missions.list(m, "logs")) {
                if (!t.push(logProgram(m, l, "ADD_UPDATE_LOG_ENTRY"))) {
                    return;
                }
            }
            for (Map<String, Object> l : Missions.list(m, "mapLayers")) {
                if (!t.push(layerProgram(m, l, Json.str(l, "creatorUid", ""), "ADD_MAPLAYER_TO_MISSION"))) {
                    return;
                }
            }
            if (rol().feedsOn()) {
                for (Map<String, Object> mf : Missions.list(m, "feeds")) {
                    Rol.Program p = feedProgram(m, mf, "create");
                    if (p != null && !t.push(p)) {
                        return;
                    }
                }
            }
            if (!Json.str(m, "parent", "").isEmpty() && !t.push(parentProgram(m))) {
                return;
            }
        }
    }

    @Override
    public Rol.Program announce(Message msg) {
        Xml fs = msg.event.detail.child("fileshare");
        String hash = fs.attr("sha256").toLowerCase(Locale.ROOT);
        Map<String, Object> res = files().get(hash);
        if (res == null) {
            return null;
        }
        byte[] data = read(Json.str(res, "hash", ""));
        if (data == null) {
            return null;
        }
        List<String> uids = new ArrayList<>();
        List<String> callsigns = new ArrayList<>();
        for (CotEvent.Dest d : msg.event.destinations()) {
            if (!d.uid.isEmpty()) {
                uids.add(d.uid);
            } else if (!d.callsign.isEmpty()) {
                callsigns.add(d.callsign);
            }
        }
        long size = data.length;
        try {
            long s = Long.parseLong(fs.attr("sizeInBytes"));
            if (s > 0) {
                size = s;
            }
        } catch (NumberFormatException e) {
            LOG.finest("file share without a size");
        }
        String name = Json.str(res, "name", hash);
        Map<String, Object> rd = new LinkedHashMap<>();
        rd.put("sha256", Json.str(res, "hash", ""));
        rd.put("senderUid", Json.write(Json.map("callsigns", callsigns, "uids", uids)));
        rd.put("name", fs.attr("name").isEmpty() ? name : fs.attr("name"));
        rd.put("filename", fs.attr("filename").isEmpty() ? name : fs.attr("filename"));
        rd.put("senderUrl", "");
        rd.put("tsStored", System.currentTimeMillis());
        rd.put("size", size);
        rd.put("senderCallsign", fs.attr("senderCallsign"));
        rd.put("localPath", "");
        return new Rol.Program("announce", "package", rd, List.of()).withPayload(List.of(new FigProto.Blob(0, data, name)));
    }

    // Programs from federates.

    @Override
    public boolean apply(Rol.Incoming in) {
        return switch (in.resource()) {
            case "mission" -> mission(in);
            case "resource" -> resource(in);
            case "data_feed" -> rol().feedsOn() && dataFeed(in);
            case "package" -> {
                packageAnnounce(in);
                yield false;
            }
            default -> {
                LOG.fine("ROL program " + in.op() + " " + in.resource() + " from " + in.from() + " not handled");
                yield false;
            }
        };
    }

    // True when a federate whose traffic lands in these groups may change this mission, which must itself federate.
    private boolean accepts(Map<String, Object> m, List<String> groups) {
        if (!federates(m)) {
            return false;
        }
        List<String> mg = groups(m);
        return mg.isEmpty() || mg.stream().anyMatch(groups::contains);
    }

    // The federate as a reader that sees only what its traffic's local groups may see.
    private static Identity reader(Rol.Incoming in) {
        return new Identity("federate:" + in.from(), false, new LinkedHashSet<>(in.groups()),
                new LinkedHashSet<>(in.groups()), "federation");
    }

    private boolean mission(Rol.Incoming in) {
        Map<String, Object> p = in.params();
        switch (in.op()) {
            case "create" -> {
                return createMission(p, in.groups(), in.origin());
            }
            case "delete" -> {
                String name = Json.str(p, "name", "");
                Map<String, Object> m = name.isEmpty() ? null : ms().get(name);
                if (!rol().deleteAllowed() || !accepts(m, in.groups())) {
                    return false;
                }
                ms().delete(MissionRoutes.name(m));
                LOG.info("federated mission deleted: " + MissionRoutes.name(m) + " from " + in.from());
                routes.notifyAll(m, "t-x-m-d", "DELETE", Json.str(p, "creatorUid", ""));
                return true;
            }
            case "update" -> {
                if (p.containsKey("changeType")) {
                    return content(in);
                }
                if (p.containsKey("mapLayer")) {
                    return layer(in);
                }
                if (p.containsKey("missionUpdateDetailsForLogEntryType")) {
                    return logEntry(in);
                }
                return false;
            }
            case "assign" -> {
                return assign(in);
            }
            default -> {
                return false;
            }
        }
    }

    private boolean createMission(Map<String, Object> md, List<String> groups, String origin) {
        String name = Json.str(md, "name", "").strip();
        String t = Json.str(md, "tool", "");
        if (name.isEmpty() || name.length() > MissionRoutes.MAX_NAME_CHARS || !t.isEmpty() && !t.equals("public")) {
            return false;
        }
        Map<String, Object> m;
        synchronized (ms()) {
            if (ms().exists(name)) {
                return false;
            }
            String guid = Json.str(md, "guid", "");
            long exp = Json.num(md, "expiration", 0);
            long roleId = Json.num(md, "defaultRoleId", 0);
            String role =
                    roleId > 0 && roleId <= ROLE_ORDER.size()
                            ? ROLE_ORDER.get((int) roleId - 1)
                            : Missions.SUBSCRIBER;
            m = Json.map("name", name, "guid", guid.isEmpty() || ms().byGuid(guid) != null ? CotEvent.newUid() : guid,
                    "created", Instant.now().toString(), "creatorUid", Json.str(md, "creatorUid", ""), "creatorUser", "",
                    "groups", new ArrayList<>(groups), "expiration", exp == 0 ? -1L : exp, "keywords", new ArrayList<>(),
                    "defaultRole", role, "tool", "public", "origin", origin == null ? "" : origin);
            for (String f : List.of("description", "chatRoom", "baseLayer", "bbox", "path", "classification", "passwordHash")) {
                if (!Json.str(md, f, "").isEmpty()) {
                    m.put(f, Json.str(md, f, ""));
                }
            }
            if (Json.bool(md, "inviteOnly", false)) {
                m.put("inviteOnly", true);
            }
            Missions.addChange(m, Missions.change("CREATE_MISSION", Json.str(md, "creatorUid", ""), null));
            m = ms().put(m);
        }
        LOG.info("federated mission created: " + name);
        routes.notifyAll(m, "t-x-m-n", "CREATE", Json.str(md, "creatorUid", ""));
        return true;
    }

    private boolean content(Rol.Incoming in) {
        Map<String, Object> mud = in.params();
        String name = Json.str(mud, "missionName", "");
        String mt = Json.str(mud, "missionTool", "");
        if (name.isEmpty() || !mt.isEmpty() && !mt.equals("public")) {
            return false;
        }
        String creator = Json.str(mud, "creatorUid", "");
        Map<String, Object> c = Json.obj(mud, "content");
        List<String> hashes = Json.strings(c, "hashes");
        List<String> uids = Json.strings(c, "uids");
        String type = Json.str(mud, "changeType", "");
        if (type.equals("ADD_CONTENT")) {
            if (!ms().exists(name)) {
                createMission(Json.map("name", name, "creatorUid", Json.str(mud, "missionCreatorUid", ""),
                        "chatRoom", Json.str(mud, "missionChatRoom", ""), "description", Json.str(mud, "missionDescription", ""),
                        "tool", "public"), in.groups(), in.origin());
            }
            Map<String, Object> m = ms().get(name);
            if (!accepts(m, in.groups())) {
                return false;
            }
            Identity who = reader(in);
            List<Map<String, Object>> newRes = new ArrayList<>();
            List<Map<String, Object>> newItems = new ArrayList<>();
            m = ms().update(MissionRoutes.name(m), x -> {
                List<Map<String, Object>> contents = Missions.list(x, "contents");
                for (String h0 : hashes) {
                    String h = h0.toLowerCase(Locale.ROOT);
                    if (!Files.validHash(h) || Missions.find(contents, "hash", h) != null) {
                        continue;
                    }
                    Map<String, Object> res = files().get(h);
                    if (res == null) {
                        res = Json.map("uid", h, "hash", h);
                    }
                    contents.add(Json.map("uid", Json.str(res, "uid", h), "hash", h, "creatorUid", creator,
                            "added", Instant.now().toString()));
                    Map<String, Object> ch = Missions.change("ADD_CONTENT", creator, Json.str(res, "uid", h));
                    ch.put("resource", res);
                    Missions.addChange(x, ch);
                    newRes.add(res);
                }
                for (String uid : uids) {
                    if (uid.isEmpty() || Missions.item(x, uid) != null) {
                        continue;
                    }
                    Map<String, Object> it = routes.item(uid, creator, routes.latestVisible(uid, who));
                    Missions.list(x, "items").add(it);
                    Map<String, Object> ch = Missions.change("ADD_CONTENT", creator, uid);
                    ch.put("item", it);
                    Missions.addChange(x, ch);
                    newItems.add(it);
                }
            });
            for (Map<String, Object> it : newItems) {
                Message cached = api.server.broker.latest(Json.str(it, "uid", ""));
                if (cached != null && MissionRoutes.readable(cached, who)) {
                    ms().setCot(MissionRoutes.name(m), Json.str(it, "uid", ""), cached.event.toXmlString());
                }
                routes.notifyChange(m, "ADD_CONTENT", creator, null, it);
            }
            for (Map<String, Object> res : newRes) {
                routes.notifyChange(m, "ADD_CONTENT", creator, res, null);
            }
            return !newRes.isEmpty() || !newItems.isEmpty();
        }
        if (type.equals("REMOVE_CONTENT")) {
            Map<String, Object> m = ms().get(name);
            if (!rol().deleteAllowed() || !accepts(m, in.groups())) {
                return false;
            }
            List<Map<String, Object>> gone = new ArrayList<>();
            List<Map<String, Object>> goneItems = new ArrayList<>();
            m = ms().update(MissionRoutes.name(m), x -> {
                List<Map<String, Object>> contents = Missions.list(x, "contents");
                for (String h0 : hashes) {
                    Map<String, Object> c0 = Missions.find(contents, "hash", h0.toLowerCase(Locale.ROOT));
                    if (c0 == null) {
                        continue;
                    }
                    contents.remove(c0);
                    Map<String, Object> res = files().get(Json.str(c0, "uid", ""));
                    if (res == null) {
                        res = Json.map("uid", Json.str(c0, "uid", ""), "hash", Json.str(c0, "hash", ""));
                    }
                    Map<String, Object> ch = Missions.change("REMOVE_CONTENT", creator, Json.str(res, "uid", ""));
                    ch.put("resource", res);
                    Missions.addChange(x, ch);
                    gone.add(res);
                }
                for (String uid : uids) {
                    Map<String, Object> it = Missions.item(x, uid);
                    if (it == null) {
                        continue;
                    }
                    Missions.list(x, "items").remove(it);
                    Map<String, Object> ch = Missions.change("REMOVE_CONTENT", creator, uid);
                    ch.put("item", it);
                    Missions.addChange(x, ch);
                    goneItems.add(it);
                }
            });
            for (Map<String, Object> it : goneItems) {
                ms().deleteCot(MissionRoutes.name(m), Json.str(it, "uid", ""));
                routes.notifyChange(m, "REMOVE_CONTENT", creator, null, it);
            }
            for (Map<String, Object> res : gone) {
                routes.notifyChange(m, "REMOVE_CONTENT", creator, res, null);
            }
            return !gone.isEmpty() || !goneItems.isEmpty();
        }
        return false;
    }

    private boolean logEntry(Rol.Incoming in) {
        Map<String, Object> lu = in.params();
        Map<String, Object> le = Json.obj(lu, "logEntry");
        String id = Json.str(lu, "id", Json.str(le, "id", ""));
        if (id.isEmpty()) {
            return false;
        }
        boolean delete = Json.str(lu, "missionUpdateDetailsForLogEntryType", "").equals("DELETE_LOG_ENTRY");
        boolean any = false;
        for (String name : Json.strings(le, "missionNames")) {
            Map<String, Object> m = ms().get(name);
            if (!accepts(m, in.groups())) {
                continue;
            }
            boolean[] changed = {false};
            m = ms().update(MissionRoutes.name(m), x -> {
                List<Map<String, Object>> logs = Missions.list(x, "logs");
                Map<String, Object> old = Missions.find(logs, "id", id);
                if (delete) {
                    if (old != null) {
                        logs.remove(old);
                        changed[0] = true;
                    }
                    return;
                }
                String now = Instant.now().toString();
                String created = isoOf(Json.str(le, "created", ""));
                if (created.isEmpty()) {
                    created = now;
                }
                String dtg = isoOf(Json.str(le, "dtg", ""));
                Map<String, Object> entry = Json.map("id", id, "content", Json.str(le, "content", ""),
                        "creatorUid", Json.str(le, "creatorUid", ""), "servertime", now, "dtg", dtg.isEmpty() ? created : dtg,
                        "created", created, "contentHashes", Json.strings(le, "contentHashes"),
                        "keywords", Json.strings(le, "keywords"));
                if (old != null) {
                    if (Json.str(old, "content", "").equals(Json.str(entry, "content", ""))
                            && Json.strings(old, "keywords").equals(Json.strings(entry, "keywords"))) {
                        return;
                    }
                    logs.set(logs.indexOf(old), entry);
                } else {
                    logs.add(entry);
                }
                Missions.addChange(x, Missions.change("CHANGE", Json.str(le, "creatorUid", ""), null));
                changed[0] = true;
            });
            if (changed[0]) {
                any = true;
                routes.sendToSubscribers(m, routes.missionEvent(m, "t-x-m-c-l", "CHANGE", Json.str(le, "creatorUid", "")), null);
            }
        }
        return any;
    }

    private boolean assign(Rol.Incoming in) {
        Map<String, Object> p = in.params();
        Map<String, Object> m = ms().get(Json.str(p, "missionName", ""));
        if (!accepts(m, in.groups())) {
            return false;
        }
        if (p.containsKey("missionExpiration")) {
            long exp = Json.num(p, "missionExpiration", -1);
            ms().update(MissionRoutes.name(m), x -> x.put("expiration", exp));
            return true;
        }
        String parent = "";
        String pn = Json.str(p, "parentMissionName", "");
        if (!pn.isEmpty()) {
            Map<String, Object> pm = ms().get(pn);
            if (pm == null || MissionRoutes.name(pm).equalsIgnoreCase(MissionRoutes.name(m))) {
                return false;
            }
            for (String cur = MissionRoutes.name(pm); !cur.isEmpty(); ) {
                Map<String, Object> up = ms().get(cur);
                if (up == null) {
                    break;
                }
                if (MissionRoutes.name(up).equalsIgnoreCase(MissionRoutes.name(m))) {
                    return false;
                }
                cur = Json.str(up, "parent", "");
            }
            parent = MissionRoutes.name(pm);
        }
        String set = parent;
        if (set.equals(Json.str(m, "parent", ""))) {
            return false;
        }
        ms().update(MissionRoutes.name(m), x -> x.put("parent", set));
        return true;
    }

    private boolean layer(Rol.Incoming in) {
        Map<String, Object> mu = in.params();
        Map<String, Object> raw = Json.obj(mu, "mapLayer");
        String uid = Json.str(raw, "uid", "");
        Map<String, Object> m = ms().get(Json.str(mu, "missionName", ""));
        if (uid.isEmpty() || !accepts(m, in.groups())) {
            return false;
        }
        String creator = Json.str(mu, "creatorUid", "");
        String kind = Json.str(mu, "type", "");
        if (kind.equals("REMOVE_MAPLAYER_FROM_MISSION")) {
            if (!rol().deleteAllowed()) {
                return false;
            }
            List<Map<String, Object>> removed = new ArrayList<>();
            m = ms().update(MissionRoutes.name(m), x -> {
                List<Map<String, Object>> layers = Missions.list(x, "mapLayers");
                Map<String, Object> l = Missions.find(layers, "uid", uid);
                if (l != null) {
                    layers.remove(l);
                    removed.add(l);
                    Map<String, Object> ch = Missions.change("REMOVE_CONTENT", creator, uid);
                    ch.put("mapLayer", l);
                    Missions.addChange(x, ch);
                }
            });
            if (removed.isEmpty()) {
                return false;
            }
            routes.notifyMapLayerChange(m, "REMOVE_CONTENT", creator, removed.getFirst());
            return true;
        }
        if (!kind.equals("ADD_MAPLAYER_TO_MISSION") && !kind.equals("UPDATE_MAPLAYER")) {
            return false;
        }
        Map<String, Object> l = new LinkedHashMap<>();
        for (String f : MissionRoutes.LAYER_FIELDS) {
            if (raw.get(f) != null) {
                l.put(f, raw.get(f));
            }
        }
        String nm = Json.str(l, "name", "").strip();
        String url = Json.str(l, "url", "");
        if (nm.isEmpty() || nm.length() > MissionRoutes.MAX_NAME_CHARS || Json.str(l, "type", "").isEmpty()
                || !url.isEmpty() && !url.matches("(?i)^(https?|file)://.*")) {
            return false;
        }
        for (String f : List.of("defaultLayer", "enabled", "ignoreErrors", "invertYCoordinate")) {
            l.put(f, Json.bool(l, f, false));
        }
        boolean[] changed = {false};
        String now = Missions.iso(Instant.now());
        m = ms().update(MissionRoutes.name(m), x -> {
            List<Map<String, Object>> layers = Missions.list(x, "mapLayers");
            Map<String, Object> old = Missions.find(layers, "uid", uid);
            if (old != null) {
                Map<String, Object> cmp = new LinkedHashMap<>(old);
                cmp.remove("createTime");
                cmp.remove("modifiedTime");
                if (cmp.equals(l)) {
                    return;
                }
                l.put("createTime", Json.str(old, "createTime", now));
                l.put("modifiedTime", now);
                layers.set(layers.indexOf(old), l);
            } else {
                l.put("createTime", now);
                l.put("modifiedTime", now);
                layers.add(l);
            }
            Map<String, Object> ch = Missions.change("ADD_CONTENT", creator, uid);
            ch.put("mapLayer", l);
            Missions.addChange(x, ch);
            changed[0] = true;
        });
        if (changed[0]) {
            routes.notifyMapLayerChange(m, "ADD_CONTENT", creator, l);
        }
        return changed[0];
    }

    private boolean dataFeed(Rol.Incoming in) {
        Map<String, Object> md = in.params();
        String feedUid = Json.str(md, "dataFeedUid", "");
        if (feedUid.isEmpty()) {
            return false;
        }
        String op = in.op();
        if (op.equals("create") || op.equals("update")) {
            Map<String, Object> existing = api.server.inputs.find(feedUid, true);
            if (existing == null || "Federation".equalsIgnoreCase(Json.str(existing, "type", ""))) {
                String name = Json.str(md, "feedName", "").strip();
                if (name.isEmpty() || !name.matches("[A-Za-z0-9 ._()-]{1,100}")) {
                    name = feedUid;
                }
                Map<String, Object> def = Json.map("kind", "feed", "uuid", feedUid, "name", name, "type", "Federation",
                        "tags", Json.strings(md, "tags"), "authType", Json.str(md, "authType", "ANONYMOUS"),
                        "archive", Json.bool(md, "archive", true), "archiveOnly", Json.bool(md, "archiveOnly", false),
                        "sync", Json.bool(md, "sync", true), "filterGroups", new ArrayList<>(in.groups()),
                        "federated", true, "enabled", true);
                api.server.inputs.save(def, existing == null ? null : org.jtak.core.Inputs.keyOf(existing));
            }
        }
        String mission = Json.str(md, "missionName", "");
        String mfUid = Json.str(md, "missionFeedUid", "");
        if (mission.isEmpty() || mfUid.isEmpty()) {
            return !op.equals("delete");
        }
        Map<String, Object> m = ms().get(mission);
        if (!accepts(m, in.groups())) {
            return false;
        }
        if (op.equals("delete")) {
            if (!rol().deleteAllowed()) {
                return false;
            }
            List<Map<String, Object>> removed = new ArrayList<>();
            m = ms().update(MissionRoutes.name(m), x -> {
                List<Map<String, Object>> feeds = Missions.list(x, "feeds");
                Map<String, Object> f = Missions.find(feeds, "uid", mfUid);
                if (f != null) {
                    feeds.remove(f);
                    removed.add(f);
                    Map<String, Object> ch = Missions.change("DELETE_DATA_FEED", "", mfUid);
                    ch.put("feed", f);
                    Missions.addChange(x, ch);
                }
            });
            if (removed.isEmpty()) {
                return false;
            }
            routes.notifyFeedChange(m, "DELETE_DATA_FEED", "", removed.getFirst());
            return true;
        }
        Map<String, Object> mf = Json.map("uid", mfUid, "dataFeedUid", feedUid, "filterCallsign", Json.str(md, "filterCallsign", ""),
                "filterCotTypes", Json.strings(md, "filterCotTypes"), "filterPolygon", Json.str(md, "filterPolygon", ""));
        boolean[] added = {false};
        m = ms().update(MissionRoutes.name(m), x -> {
            List<Map<String, Object>> feeds = Missions.list(x, "feeds");
            Map<String, Object> old = Missions.find(feeds, "uid", mfUid);
            if (old != null) {
                if (old.equals(mf)) {
                    return;
                }
                feeds.remove(old);
            }
            feeds.add(mf);
            Map<String, Object> ch = Missions.change("CREATE_DATA_FEED", "", mfUid);
            ch.put("feed", mf);
            Missions.addChange(x, ch);
            added[0] = true;
        });
        if (added[0]) {
            routes.notifyFeedChange(m, "CREATE_DATA_FEED", "", mf);
        }
        return added[0];
    }

    private boolean resource(Rol.Incoming in) {
        Map<String, Object> rr = in.params();
        String hash = Json.str(rr, "hash", "").toLowerCase(Locale.ROOT);
        if (in.op().equals("create")) {
            if (in.payload().isEmpty()) {
                return false;
            }
            byte[] data = in.payload().getFirst().data();
            if (data.length > (long) api.config().maxUploadMB << 20) {
                return false;
            }
            String got = sha256(data);
            if (!hash.isEmpty() && !got.equals(hash)) {
                LOG.warning("federated file " + Json.str(rr, "name", "") + " from " + in.from() + " does not match its hash");
                return false;
            }
            Map<String, Object> existing = files().get(got);
            if (existing != null && got.equals(Json.str(existing, "hash", "")) && files().exists(got)) {
                return false;
            }
            try {
                files().put(data);
            } catch (IOException e) {
                LOG.warning("could not save a federated file from " + in.from() + ": " + e.getMessage());
                return false;
            }
            String uid = Json.str(rr, "uid", "");
            String name = SyncRoutes.safeName(firstOf(Json.str(rr, "name", ""), Json.str(rr, "filename", ""), got));
            Map<String, Object> rec = Json.map("uid", uid.isEmpty() ? got : uid, "hash", got, "name", name.isEmpty() ? got : name,
                    "mimeType", firstOf(Json.str(rr, "mimeType", ""), "application/octet-stream"), "size", (long) data.length,
                    "keywords", Json.strings(rr, "keywords"), "creatorUid", Json.str(rr, "creatorUid", ""),
                    "submitter", Json.str(rr, "submitter", ""), "groups", new ArrayList<>(in.groups()));
            if (!Json.str(rr, "tool", "").isEmpty()) {
                rec.put("tool", Json.str(rr, "tool", ""));
            }
            String sub = isoOf(Json.str(rr, "submissionTime", ""));
            if (!sub.isEmpty()) {
                rec.put("submitted", sub);
            }
            long exp = Json.num(rr, "expiration", 0);
            rec.put("expiration", exp == 0 ? -1L : exp);
            if (rr.get("latitude") != null && rr.get("longitude") != null) {
                rec.put("lat", Json.dbl(rr, "latitude", 0));
                rec.put("lon", Json.dbl(rr, "longitude", 0));
                if (rr.get("altitude") != null) {
                    rec.put("alt", Json.dbl(rr, "altitude", 0));
                }
            }
            files().record(rec);
            LOG.info("federated file received: " + name + " (" + data.length + " bytes) from " + in.from());
            return true;
        }
        if (in.op().equals("update")) {
            Map<String, Object> res = Files.validHash(hash) ? files().get(hash) : null;
            if (res == null) {
                return false;
            }
            Map<String, Object> upd = new LinkedHashMap<>(res);
            long exp = Json.num(rr, "expiration", 0);
            if (exp != 0) {
                upd.put("expiration", exp);
            }
            if (!Json.strings(rr, "keywords").isEmpty()) {
                upd.put("keywords", Json.strings(rr, "keywords"));
            }
            for (String f : List.of("name", "mimeType", "tool")) {
                if (!Json.str(rr, f, "").isEmpty()) {
                    upd.put(f, f.equals("name") ? SyncRoutes.safeName(Json.str(rr, f, "")) : Json.str(rr, f, ""));
                }
            }
            if (upd.equals(res)) {
                return false;
            }
            files().update(Json.str(res, "uid", ""), upd);
            return true;
        }
        return false;
    }

    private void packageAnnounce(Rol.Incoming in) {
        if (!in.op().equals("announce")) {
            return;
        }
        Map<String, Object> rd = in.params();
        String hash = Json.str(rd, "sha256", "").toLowerCase(Locale.ROOT);
        if (!Files.validHash(hash)) {
            return;
        }
        String name = SyncRoutes.safeName(firstOf(Json.str(rd, "filename", ""), Json.str(rd, "name", ""), hash + ".zip"));
        if (name.isEmpty()) {
            name = hash + ".zip";
        }
        if (files().get(hash) == null || !files().exists(hash)) {
            if (in.payload().isEmpty()) {
                LOG.warning("federated data package " + name + " from " + in.from() + " came without its file");
                return;
            }
            byte[] data = in.payload().getFirst().data();
            if (data.length > (long) api.config().maxUploadMB << 20 || !sha256(data).equals(hash)) {
                LOG.warning("federated data package " + name + " from " + in.from() + " does not match its hash");
                return;
            }
            try {
                files().put(data);
            } catch (IOException e) {
                LOG.warning("could not save federated data package " + name + " from " + in.from() + ": " + e.getMessage());
                return;
            }
            files().record(Json.map("uid", hash, "hash", hash, "name", name, "mimeType", "application/x-zip-compressed",
                    "size", (long) data.length, "keywords", new ArrayList<>(List.of("missionpackage")), "tool", "public",
                    "submitter", "federate:" + in.from(), "groups", new ArrayList<>(in.groups())));
        }
        Map<String, Object> dests;
        try {
            dests = Json.parseObject(Json.str(rd, "senderUid", "{}"));
        } catch (RuntimeException e) {
            dests = Map.of();
        }
        CotEvent e = CotEvent.create(CotEvent.newUid(), "b-f-t-r", 100);
        e.how = "h-e";
        e.hae = 9999999;
        e.ce = 9999999;
        e.le = 9999999;
        long size = Math.max(0, Json.num(rd, "size", 0));
        e.detail.add("fileshare").attr("sha256", hash).attr("senderUid", "")
                .attr("name", firstOf(Json.str(rd, "name", ""), name)).attr("filename", name)
                .attr("senderUrl", contentUrl(hash)).attr("sizeInBytes", Long.toString(size))
                .attr("senderCallsign", Json.str(rd, "senderCallsign", ""));
        List<String> uids = Json.strings(dests, "uids");
        List<String> callsigns = Json.strings(dests, "callsigns");
        if (!uids.isEmpty() || !callsigns.isEmpty()) {
            Xml marti = e.detail.add("marti");
            for (String u : uids) {
                marti.add("dest").attr("uid", u);
            }
            for (String c : callsigns) {
                marti.add("dest").attr("callsign", c);
            }
        }
        api.server.broker.receiveFederated(in.client(), e, new LinkedHashSet<>(in.groups()), 1, true);
        LOG.info("federated data package " + name + " announced from " + in.from());
    }

    private String contentUrl(String hash) {
        var c = api.config();
        boolean tls = c.httpsPort > 0;
        String host = api.server.publicHost();
        return (tls ? "https://" : "http://") + org.jtak.util.Hosts.forUrl(host) + ":" + (tls ? c.httpsPort : c.httpPort)
                + "/Marti/sync/content?hash=" + hash;
    }

    private static String firstOf(String... v) {
        for (String s : v) {
            if (s != null && !s.isEmpty()) {
                return s;
            }
        }
        return "";
    }

    static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
