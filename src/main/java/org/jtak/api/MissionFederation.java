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
    static final Logger LOG = Logger.getLogger(MissionFederation.class.getName());
    static final long MAX_PAYLOAD_BYTES = (8L << 20) - (64 << 10);
    static final List<String> ROLE_ORDER = List.of(Missions.OWNER, Missions.SUBSCRIBER, Missions.READONLY);

    private final Api api;
    private final MissionPrograms programs;
    private final MissionRoutes routes;

    MissionFederation(Api api, MissionRoutes routes) {
        this.api = api;
        this.programs = new MissionPrograms(api, this);
        this.routes = routes;
    }

    Rol rol() {
        return api.server.federation.rol();
    }

    private Missions ms() {
        return api.server.missions;
    }

    Files files() {
        return api.server.files;
    }

    static String tool(Map<String, Object> m) {
        String t = Json.str(m, "tool", "");
        return t.isEmpty() ? "public" : t;
    }

    /** Whether a mission's changes go to federates. */
    boolean federates(Map<String, Object> m) {
        return m != null && rol().missionsOn() && tool(m).equals("public");
    }

    static List<String> groups(Map<String, Object> m) {
        return Json.strings(m, "groups");
    }

    static String isoOf(String rolTime) {
        Instant t = CotEvent.timeOrNull(rolTime);
        return t == null ? "" : t.toString();
    }

    // The federate a mission came from as the hub policy knows it, or null for a mission made on this server.
    private static Map<String, Object> source(Map<String, Object> m) {
        Map<String, Object> from = Json.obj(m, "receivedFrom");
        return from.isEmpty() && Json.str(m, "origin", "").isEmpty() ? null : from;
    }

    private void send(Map<String, Object> m, Rol.Program p) {
        rol().broadcast(p.from(source(m)));
    }

    void created(Map<String, Object> m) {
        if (federates(m)) {
            send(m, new Rol.Program("create", "mission", MissionPrograms.meta(m), groups(m)));
        }
    }

    void deleted(Map<String, Object> m, String creator) {
        if (federates(m)) {
            Map<String, Object> md = Json.map("type", "MissionMetadata", "name", MissionRoutes.name(m),
                    "creatorUid", creator == null ? "" : creator, "tool", tool(m));
            send(m, new Rol.Program("delete", "mission", md, groups(m)));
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
                send(m, programs.resource(res, groups(m), true));
            }
            hashes.add(Json.str(res, "hash", ""));
        }
        if (it != null) {
            uids.add(Json.str(it, "uid", ""));
        }
        send(m, MissionPrograms.contentUpdate(m, type, creator, hashes, uids));
    }

    void log(Map<String, Object> m, Map<String, Object> l, boolean deleted) {
        if (federates(m)) {
            send(m, MissionPrograms.logProgram(m, l, deleted ? "DELETE_LOG_ENTRY" : "ADD_UPDATE_LOG_ENTRY"));
        }
    }

    void parent(Map<String, Object> m) {
        if (federates(m)) {
            send(m, MissionPrograms.parentProgram(m));
        }
    }

    void expiration(Map<String, Object> m) {
        if (federates(m)) {
            send(m, new Rol.Program("assign", "mission", Json.map("missionName", MissionRoutes.name(m),
                    "missionExpiration", Json.num(m, "expiration", -1)), groups(m)));
        }
    }

    void feed(Map<String, Object> m, Map<String, Object> mf, String op) {
        if (federates(m) && rol().feedsOn()) {
            Rol.Program p = programs.feedProgram(m, mf, op);
            if (p != null) {
                send(m, p);
            }
        }
    }

    void mapLayer(Map<String, Object> m, Map<String, Object> l, String creator, String kind) {
        if (federates(m)) {
            send(m, MissionPrograms.layerProgram(m, l, creator, kind));
        }
    }

    @Override
    public void snapshot(Rol.Target t) {
        List<Map<String, Object>> children = new ArrayList<>();
        for (Map<String, Object> m : ms().all()) {
            if (!federates(m) || !t.node().isEmpty() && t.node().equals(Json.str(m, "origin", ""))) {
                continue;
            }
            List<String> g = groups(m);
            Map<String, Object> from = source(m);
            if (!t.push(new Rol.Program("create", "mission", MissionPrograms.meta(m), g).from(from))) {
                return;
            }
            List<String> hashes = new ArrayList<>();
            List<String> uids = new ArrayList<>();
            for (Map<String, Object> c : Missions.list(m, "contents")) {
                Map<String, Object> res = files().get(Json.str(c, "uid", ""));
                if (res != null) {
                    if (!t.push(programs.resource(res, g, true).from(from))) {
                        return;
                    }
                    hashes.add(Json.str(res, "hash", ""));
                }
            }
            for (Map<String, Object> it : Missions.list(m, "items")) {
                uids.add(Json.str(it, "uid", ""));
            }
            if (hashes.size() + uids.size() > 0 && !t.push(MissionPrograms.contentUpdate(m, "ADD_CONTENT", Json.str(m, "creatorUid", ""), hashes, uids).from(from))) {
                return;
            }
            for (Map<String, Object> l : Missions.list(m, "logs")) {
                if (!t.push(MissionPrograms.logProgram(m, l, "ADD_UPDATE_LOG_ENTRY").from(from))) {
                    return;
                }
            }
            for (Map<String, Object> l : Missions.list(m, "mapLayers")) {
                if (!t.push(MissionPrograms.layerProgram(m, l, Json.str(l, "creatorUid", ""), "ADD_MAPLAYER_TO_MISSION").from(from))) {
                    return;
                }
            }
            if (rol().feedsOn()) {
                for (Map<String, Object> mf : Missions.list(m, "feeds")) {
                    Rol.Program p = programs.feedProgram(m, mf, "create");
                    if (p != null && !t.push(p.from(from))) {
                        return;
                    }
                }
            }
            if (!Json.str(m, "parent", "").isEmpty()) {
                children.add(m);
            }
        }
        // Parents go last because the other server needs both missions first.
        for (Map<String, Object> m : children) {
            if (!t.push(MissionPrograms.parentProgram(m).from(source(m)))) {
                return;
            }
        }
    }

    @Override
    public Rol.Program announce(Message msg) {
        Xml fs = msg.event.detail.child("fileshare");
        String hash = fs.attr("sha256").toLowerCase(Locale.ROOT);
        Map<String, Object> res = msg.from == null ? files().get(hash) : api.visibleFile(msg.from.identity(), hash);
        if (res == null) {
            return null;
        }
        byte[] data = programs.read(Json.str(res, "hash", ""));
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

    @Override
    public boolean apply(Rol.Incoming in) {
        return switch (in.resource()) {
            case "mission" -> mission(in);
            case "resource" -> programs.resource(in);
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

    /** Whether an event's sender may change a mission, which only limits other servers. */
    boolean mayWrite(Message sent, Map<String, Object> m) {
        return !sent.from.kind.equals("federate")
                || accepts(m, List.copyOf(sent.groups)) && api.server.federation.missionAllowed(sent.from, MissionRoutes.name(m));
    }

    // The federate as a reader that sees only what its traffic's local groups may see.
    private static Identity reader(Rol.Incoming in) {
        return new Identity("federate:" + in.from(), false, new LinkedHashSet<>(in.groups()),
                new LinkedHashSet<>(in.groups()), "federation");
    }

    /** The file with this content that the federate's groups may see. */
    Map<String, Object> visibleFile(Rol.Incoming in, String hash) {
        Identity who = reader(in);
        return files().get(hash, rec -> Api.visible(who, Json.strings(rec, "groups"), null));
    }

    private boolean mission(Rol.Incoming in) {
        Map<String, Object> p = in.params();
        switch (in.op()) {
            case "create" -> {
                return createMission(p, in);
            }
            case "delete" -> {
                String name = Json.str(p, "name", "");
                Map<String, Object> m = name.isEmpty() ? null : ms().get(name);
                if (!rol().deleteAllowed() || !accepts(m, in.groups())) {
                    return false;
                }
                ms().delete(MissionRoutes.name(m));
                LOG.info("federated mission deleted: " + MissionRoutes.name(m) + " from " + in.from());
                routes.notices.notifyAll(m, "t-x-m-d", "DELETE", Json.str(p, "creatorUid", ""));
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

    private boolean createMission(Map<String, Object> md, Rol.Incoming in) {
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
                    "groups", new ArrayList<>(in.groups()), "expiration", exp == 0 ? -1L : exp, "keywords", new ArrayList<>(),
                    "defaultRole", role, "tool", "public", "origin", in.origin() == null ? "" : in.origin(), "receivedFrom", in.sender());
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
        routes.notices.notifyAll(m, "t-x-m-n", "CREATE", Json.str(md, "creatorUid", ""));
        return true;
    }

    private boolean content(Rol.Incoming in) {
        Map<String, Object> mud = in.params();
        String tool = Json.str(mud, "missionTool", "");
        if (Json.str(mud, "missionName", "").isEmpty() || !tool.isEmpty() && !tool.equals("public")) {
            return false;
        }
        return switch (Json.str(mud, "changeType", "")) {
            case "ADD_CONTENT" -> addContent(in, mud);
            case "REMOVE_CONTENT" -> removeContent(in, mud);
            default -> false;
        };
    }

    private boolean addContent(Rol.Incoming in, Map<String, Object> mud) {
        String name = Json.str(mud, "missionName", "");
        String creator = Json.str(mud, "creatorUid", "");
        Map<String, Object> c = Json.obj(mud, "content");
        List<String> hashes = Json.strings(c, "hashes");
        List<String> uids = Json.strings(c, "uids");
        if (!ms().exists(name)) {
            createMission(Json.map("name", name, "creatorUid", Json.str(mud, "missionCreatorUid", ""),
                    "chatRoom", Json.str(mud, "missionChatRoom", ""), "description", Json.str(mud, "missionDescription", ""),
                    "tool", "public"), in);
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
                Map<String, Object> res = visibleFile(in, h);
                if (res == null && files().get(h) != null) {
                    continue;
                }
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
                Map<String, Object> it = routes.contents.item(uid, creator, routes.contents.latestVisible(uid, who));
                Missions.list(x, "items").add(it);
                Map<String, Object> ch = Missions.change("ADD_CONTENT", creator, uid);
                ch.put("item", it);
                Missions.addChange(x, ch);
                newItems.add(it);
            }
        });
        for (Map<String, Object> it : newItems) {
            Message cached = api.server.broker.latest(Json.str(it, "uid", ""));
            if (cached != null && MissionContents.readable(cached, who)) {
                ms().setCot(MissionRoutes.name(m), Json.str(it, "uid", ""), cached.event.toXmlString());
            }
            routes.notices.notifyChange(m, "ADD_CONTENT", creator, null, it);
        }
        for (Map<String, Object> res : newRes) {
            routes.notices.notifyChange(m, "ADD_CONTENT", creator, res, null);
        }
        return !newRes.isEmpty() || !newItems.isEmpty();
    }

    private boolean removeContent(Rol.Incoming in, Map<String, Object> mud) {
        String name = Json.str(mud, "missionName", "");
        String creator = Json.str(mud, "creatorUid", "");
        Map<String, Object> c = Json.obj(mud, "content");
        List<String> hashes = Json.strings(c, "hashes");
        List<String> uids = Json.strings(c, "uids");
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
            routes.notices.notifyChange(m, "REMOVE_CONTENT", creator, null, it);
        }
        for (Map<String, Object> res : gone) {
            routes.notices.notifyChange(m, "REMOVE_CONTENT", creator, res, null);
        }
        return !gone.isEmpty() || !goneItems.isEmpty();
    }

    private boolean logEntry(Rol.Incoming in) {
        Map<String, Object> lu = in.params();
        Map<String, Object> le = Json.obj(lu, "logEntry");
        String id = Json.str(lu, "id", Json.str(le, "id", ""));
        if (id.isEmpty()) {
            return false;
        }
        boolean delete = Json.str(lu, "missionUpdateDetailsForLogEntryType", "").equals("DELETE_LOG_ENTRY");
        if (delete && !rol().deleteAllowed()) {
            return false;
        }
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
                routes.notices.sendToSubscribers(m, routes.notices.missionEvent(m, "t-x-m-c-l", "CHANGE", Json.str(le, "creatorUid", "")), null);
            }
        }
        return any;
    }

    // True when an expiration in epoch seconds comes before the current one, where zero or less means never.
    static boolean endsSooner(long next, long current) {
        return next > 0 && (current <= 0 || next < current);
    }

    private boolean assign(Rol.Incoming in) {
        Map<String, Object> p = in.params();
        Map<String, Object> m = ms().get(Json.str(p, "missionName", ""));
        if (!accepts(m, in.groups())) {
            return false;
        }
        if (p.containsKey("missionExpiration")) {
            long exp = Json.num(p, "missionExpiration", -1);
            if (!rol().deleteAllowed() && endsSooner(exp, Json.num(m, "expiration", -1))) {
                return false;
            }
            ms().update(MissionRoutes.name(m), x -> x.put("expiration", exp));
            return true;
        }
        String parent = "";
        String pn = Json.str(p, "parentMissionName", "");
        if (!pn.isEmpty()) {
            Map<String, Object> pm = ms().get(pn);
            if (!accepts(pm, in.groups()) || MissionRoutes.name(pm).equalsIgnoreCase(MissionRoutes.name(m))) {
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
            routes.notices.notifyMapLayerChange(m, "REMOVE_CONTENT", creator, removed.getFirst());
            return true;
        }
        if (!kind.equals("ADD_MAPLAYER_TO_MISSION") && !kind.equals("UPDATE_MAPLAYER")) {
            return false;
        }
        Map<String, Object> l = new LinkedHashMap<>();
        for (String f : MissionLayers.LAYER_FIELDS) {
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
            routes.notices.notifyMapLayerChange(m, "ADD_CONTENT", creator, l);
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
            List<String> feedGroups = existing == null ? List.of() : Json.strings(existing, "filterGroups");
            if (!feedGroups.isEmpty() && feedGroups.stream().noneMatch(in.groups()::contains)) {
                return false;
            }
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
            routes.notices.notifyFeedChange(m, "DELETE_DATA_FEED", "", removed.getFirst());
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
            routes.notices.notifyFeedChange(m, "CREATE_DATA_FEED", "", mf);
        }
        return added[0];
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
        if (visibleFile(in, hash) == null || !files().exists(hash)) {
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
            files().recordUnlessTaken(Json.map("uid", hash, "hash", hash, "name", name, "mimeType", "application/x-zip-compressed",
                    "size", (long) data.length, "keywords", new ArrayList<>(List.of("missionpackage")), "tool", "public",
                    "submitter", "federate:" + in.from(), "groups", new ArrayList<>(in.groups())), old -> false);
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

    static String firstOf(String... v) {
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
