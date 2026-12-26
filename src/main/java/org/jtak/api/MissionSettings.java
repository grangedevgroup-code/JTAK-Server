package org.jtak.api;

import org.jtak.auth.Bcrypt;
import org.jtak.auth.Identity;
import org.jtak.core.Message;
import org.jtak.core.Missions;
import org.jtak.core.Missions.MissionException;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.store.Files;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The mission API's keywords, password, expiration, parent, external data, properties and copies. */
final class MissionSettings {
    private static final int MAX_LINK_BYTES = 1 << 20;
    private final Api api;
    private final MissionRoutes missions;

    MissionSettings(Api api, MissionRoutes missions) {
        this.api = api;
        this.missions = missions;
    }

    static List<String> readKeywords(Request q) throws IOException {
        Object v;
        try {
            v = Json.parse(new String(q.body(64 << 10), java.nio.charset.StandardCharsets.UTF_8));
        } catch (Json.ParseException e) {
            return null;
        }
        if (!(v instanceof List<?> l)) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (Object o : l) {
            if (o != null && !o.toString().isBlank()) {
                out.add(o.toString());
            }
        }
        return MissionRoutes.uniqueSorted(out);
    }

    Response keywords(Request q, MissionRoutes.Target t, String single) throws IOException {
        Map<String, Object> m = missions.load(q, t);
        if (q.method.equals("GET") || q.method.equals("HEAD")) {
            return Response.apiResult("java.lang.String", Json.strings(m, "keywords"));
        }
        missions.require(q, m, "MISSION_WRITE");
        List<String> kws = null;
        if (!q.method.equals("DELETE")) {
            kws = readKeywords(q);
            if (kws == null) {
                return MissionRoutes.error(400, "expected a JSON list of keywords");
            }
        }
        List<String> add = kws;
        String creator = missions.callerUid(q);
        m = missions.ms().update(MissionRoutes.name(m), x -> {
            List<String> cur = new ArrayList<>(Json.strings(x, "keywords"));
            if (add != null) {
                cur.addAll(add);
                x.put("keywords", MissionRoutes.uniqueSorted(cur));
            } else if (single != null) {
                cur.remove(single);
                x.put("keywords", cur);
            } else {
                x.put("keywords", new ArrayList<>());
            }
            Missions.addChange(x, Missions.change("CHANGE", creator, null));
        });
        missions.notices.sendToSubscribers(m, missions.notices.missionEvent(m, "t-x-m-c-k", "CHANGE", creator));
        return Response.apiResult("Mission", List.of(missions.missionJson(Api.who(q), m, MissionRoutes.Opts.NONE)));
    }

    Response password(Request q, MissionRoutes.Target t) {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_SET_PASSWORD");
        String pw = q.query("password", "");
        if (q.method.equals("PUT") && pw.isEmpty()) {
            return MissionRoutes.error(400, "password is required");
        }
        String hash = q.method.equals("DELETE") ? "" : Bcrypt.hash(pw);
        missions.ms().update(MissionRoutes.name(m), x -> {
            x.put("passwordHash", hash);
            Missions.endTokens(x);
        });
        return Response.empty(200);
    }

    Response expiration(Request q, MissionRoutes.Target t) {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_SET_PASSWORD");
        long exp;
        try {
            exp = Long.parseLong(q.query("expiration", "").strip());
        } catch (NumberFormatException e) {
            return MissionRoutes.error(400, "expiration must be seconds since 1970 or -1");
        }
        missions.fed.expiration(missions.ms().update(MissionRoutes.name(m), x -> x.put("expiration", exp)));
        return Response.empty(200);
    }

    Response setParent(Request q, MissionRoutes.Target t, String parentName) {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_WRITE");
        String parent = "";
        if (parentName != null && !q.method.equals("DELETE")) {
            Map<String, Object> p = missions.ms().get(parentName);
            if (p == null || !MissionRoutes.visible(Api.who(q), p)) {
                return MissionRoutes.error(404, "parent mission not found");
            }
            if (MissionRoutes.name(p).equalsIgnoreCase(MissionRoutes.name(m))) {
                return MissionRoutes.error(400, "a mission cannot be its own parent");
            }
            parent = MissionRoutes.name(p);
        }
        try {
            missions.fed.parent(missions.ms().setParent(MissionRoutes.name(m), parent));
        } catch (MissionException e) {
            return MissionRoutes.error(e.status, e.getMessage());
        }
        return Response.empty(200);
    }

    Response parent(Request q, MissionRoutes.Target t) {
        Map<String, Object> m = missions.load(q, t);
        Map<String, Object> p = missions.ms().get(Json.str(m, "parent", ""));
        if (p == null || !MissionRoutes.visible(Api.who(q), p)) {
            return MissionRoutes.error(404, "no parent mission");
        }
        return Response.apiResult("Mission", missions.listedJson(q, p));
    }

    Response children(Request q, MissionRoutes.Target t) {
        Map<String, Object> m = missions.load(q, t);
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> c : missions.ms().all()) {
            if (Json.str(c, "parent", "").equalsIgnoreCase(MissionRoutes.name(m)) && MissionRoutes.visible(Api.who(q), c)) {
                data.add(missions.listedJson(q, c));
            }
        }
        return Response.apiResult("Mission", data);
    }

    Response externalData(Request q, MissionRoutes.Target t, String uid) throws IOException {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_WRITE");
        String creator = missions.callerUid(q);
        if (q.method.equals("DELETE")) {
            Map<String, Object> link = Missions.link(m, uid);
            if (link == null) {
                return MissionRoutes.error(404, "external data not found");
            }
            changeLink(MissionRoutes.name(m), "REMOVE_CONTENT", creator, link);
            return Response.empty(200);
        }
        if (!q.method.equals("POST") && !q.method.equals("PUT")) {
            return MissionRoutes.unknown();
        }
        Map<String, Object> body;
        try {
            body = Json.parseObject(new String(q.body(MAX_LINK_BYTES), java.nio.charset.StandardCharsets.UTF_8));
        } catch (Json.ParseException e) {
            return MissionRoutes.error(400, "expected JSON");
        }
        body.put("uid", MissionRoutes.first(Missions.linkUid(body), CotEvent.newUid()));
        Map<String, Object> link = MissionRoutes.linkJson(body);
        changeLink(MissionRoutes.name(m), "ADD_CONTENT", creator, link);
        return MissionRoutes.created(Response.apiResult("com.bbn.marti.sync.model.ExternalMissionData", link));
    }

    Response externalDataChanged(Request q, MissionRoutes.Target t, String uid) throws IOException {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_WRITE");
        Map<String, Object> link = Missions.link(m, uid);
        if (link == null) {
            return MissionRoutes.error(404, "external data not found");
        }
        String notes = q.query("notes", Json.str(link, "notes", ""));
        String accessToken = q.bodyText().strip();
        noteOnLink(MissionRoutes.name(m), uid, missions.callerUid(q), notes, accessToken);
        return Response.empty(200);
    }

    /** Saves a mission's link to outside data or takes it away, and tells the subscribers. */
    void changeLink(String mission, String type, String author, Map<String, Object> link) {
        Map<String, Object> m = missions.ms().update(mission, x -> {
            List<Map<String, Object>> links = Missions.list(x, "externalData");
            links.removeIf(old -> Missions.linkUid(old).equals(Missions.linkUid(link)));
            if (type.equals("ADD_CONTENT")) {
                links.add(link);
            }
            recordLink(x, type, author, link);
        });
        missions.notices.notifyLink(m, type, author, link, "");
    }

    /** Saves new notes on a link and tells the subscribers, with the token that opens the outside data. */
    void noteOnLink(String mission, String uid, String author, String notes, String accessToken) {
        Map<String, Object> m = missions.ms().update(mission, x -> {
            Map<String, Object> link = Missions.link(x, uid);
            if (link != null) {
                link.put("notes", notes);
                recordLink(x, "ADD_CONTENT", author, link);
            }
        });
        Map<String, Object> noted = Missions.link(m, uid);
        if (noted != null) {
            missions.notices.notifyLink(m, "ADD_CONTENT", author, noted, accessToken);
        }
    }

    private static void recordLink(Map<String, Object> m, String type, String author, Map<String, Object> link) {
        Map<String, Object> change = Missions.change(type, author, null);
        change.put("externalData", MissionRoutes.linkJson(link));
        Missions.addChange(m, change);
    }

    Response properties(Request q, MissionRoutes.Target t, String key) throws IOException {
        Map<String, Object> m = missions.load(q, t);
        Map<String, Object> props = Json.obj(m, "properties");
        switch (q.method) {
            case "GET", "HEAD" -> {
                if (key != null) {
                    if (!props.containsKey(key)) {
                        return MissionRoutes.error(404, "no property with that key");
                    }
                    return Response.apiResult("MissionProperty", Json.map("key", key, "value", String.valueOf(props.get(key))));
                }
                String prefix = q.query("prefix", "");
                List<Map<String, Object>> out = new ArrayList<>();
                for (Map.Entry<String, Object> e : new TreeMap<>(props).entrySet()) {
                    if (e.getKey().startsWith(prefix)) {
                        out.add(Json.map("key", e.getKey(), "value", String.valueOf(e.getValue())));
                    }
                }
                return Response.apiResult("MissionProperty", out);
            }
            case "PUT", "POST" -> {
                missions.require(q, m, "MISSION_WRITE");
                Map<String, Object> body;
                try {
                    body = Json.parseObject(new String(q.body(128 << 10), java.nio.charset.StandardCharsets.UTF_8));
                } catch (Json.ParseException e) {
                    body = Map.of();
                }
                String k = Json.str(body, "key", "");
                String v = Json.str(body, "value", "");
                if (k.isEmpty() || k.length() > MissionRoutes.MAX_NAME_CHARS || v.length() > 64 << 10) {
                    return MissionRoutes.error(400, "expected a key up to 255 characters and a value up to 64 KB");
                }
                String creator = MissionRoutes.first(q.query("creatorUid"), missions.callerUid(q));
                try {
                    m = missions.ms().update(MissionRoutes.name(m), x -> {
                        Map<String, Object> p = Missions.object(x, "properties");
                        if (!p.containsKey(k) && p.size() >= 1000) {
                            throw new MissionException(400, "a mission can have up to 1000 properties");
                        }
                        p.put(k, v);
                        Missions.addChange(x, Missions.change("CHANGE", creator, k));
                    });
                } catch (MissionException e) {
                    return MissionRoutes.error(e.status, e.getMessage());
                }
                missions.notices.sendToSubscribers(m, missions.notices.missionEvent(m, "t-x-m-c", "CHANGE", creator));
                return Response.apiResult("MissionProperty", Json.map("key", k, "value", v));
            }
            case "DELETE" -> {
                missions.require(q, m, "MISSION_WRITE");
                String creator = MissionRoutes.first(q.query("creatorUid"), missions.callerUid(q));
                missions.ms().update(MissionRoutes.name(m), x -> {
                    if (key == null) {
                        x.remove("properties");
                    } else {
                        Missions.object(x, "properties").remove(key);
                    }
                    Missions.addChange(x, Missions.change("CHANGE", creator, key));
                });
                return Response.empty(200);
            }
            default -> {
                return MissionRoutes.unknown();
            }
        }
    }

    Response copy(Request q, MissionRoutes.Target t) {
        Map<String, Object> src = missions.load(q, t);
        missions.require(q, src, "MISSION_READ");
        String copyName = q.query("copyName", "").strip();
        if (!MissionRoutes.validName(copyName)) {
            return MissionRoutes.error(400, "copyName is required");
        }
        Identity id = Api.who(q);
        if (!missions.mayCreate(id)) {
            return MissionRoutes.error(403, "you are not in a group allowed to create missions");
        }
        String creator = missions.callerUid(q);
        Map<String, Object> m;
        synchronized (missions.ms()) {
            if (missions.ms().exists(copyName)) {
                return MissionRoutes.error(409, "a mission with that name already exists");
            }
            Map<String, Object> c = Json.parseObject(Json.write(src));
            c.put("name", copyName);
            c.put("guid", CotEvent.newUid());
            c.put("created", Instant.now().toString());
            c.put("creatorUid", creator);
            c.put("creatorUser", id.anonymous() ? "" : id.name());
            for (String k : List.of("parent", "subs", "invites", "logs", "changes", "properties", "passwordHash", "accessVersion", "origin")) {
                c.remove(k);
            }
            c.put("nextSeq", 0L);
            if (MissionRoutes.has(q, "copyPath")) {
                c.put("path", q.query("copyPath", ""));
            }
            if (MissionRoutes.has(q, "defaultRole") && !Missions.normalizeRole(q.query("defaultRole")).isEmpty()) {
                c.put("defaultRole", Missions.normalizeRole(q.query("defaultRole")));
            }
            if (!q.query("password", "").isEmpty()) {
                c.put("passwordHash", Bcrypt.hash(q.query("password")));
            }
            if (!creator.isEmpty()) {
                Missions.list(c, "subs").add(Json.map("clientUid", creator, "username", id.name(),
                        "role", Missions.OWNER, "created", Instant.now().toString()));
            }
            Missions.addChange(c, Missions.change("CREATE_MISSION", creator, null));
            m = missions.ms().put(c);
        }
        for (Map<String, Object> it : Missions.list(src, "items")) {
            String x = missions.ms().cot(MissionRoutes.name(src), Json.str(it, "uid", ""));
            if (x != null) {
                missions.ms().setCot(MissionRoutes.name(m), Json.str(it, "uid", ""), x);
            }
        }
        MissionRoutes.LOG.info("mission copied from " + MissionRoutes.name(src) + " to " + MissionRoutes.name(m) + " by " + id.name());
        missions.notices.notifyAll(m, "t-x-m-n", "CREATE", creator);
        missions.fed.created(m);
        Map<String, Object> out = missions.missionJson(Api.who(q), m, MissionRoutes.Opts.NONE);
        if (!creator.isEmpty()) {
            out.put("token", missions.ms().signToken(creator, id.name(), m));
            out.put("ownerRole", Missions.roleJson(Missions.OWNER));
        }
        return Response.apiResult("Mission", List.of(out));
    }

    Response send(Request q, MissionRoutes.Target t) throws IOException {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_READ");
        List<String> contacts = new ArrayList<>();
        for (String c : q.query.getOrDefault("contacts", List.of())) {
            contacts.addAll(MissionRoutes.splitList(c));
        }
        if (contacts.isEmpty()) {
            return MissionRoutes.error(400, "empty contacts array");
        }
        Identity id = Api.who(q);
        // The receivers may see less than the sender, so the package holds only what the mission itself keeps.
        List<Packages.Entry> archive = missions.contents.archiveOf(m, uid -> missions.ms().cot(MissionRoutes.name(m), uid));
        Files.Stored st = api.server.files.put(out -> Packages.writeZip(archive, out));
        String fileName = MissionRoutes.first(SyncRoutes.safeName(MissionRoutes.name(m)), "mission") + ".zip";
        api.server.files.record(Json.map("uid", st.hash(), "hash", st.hash(), "name", fileName,
                "mimeType", "application/zip", "size", st.size(), "keywords", List.of("missionpackage"),
                "tool", "public", "creatorUid", missions.callerUid(q), "submitter", id.name(),
                "groups", Json.strings(m, "groups"), "package", true));
        String url = api.offeredFileUrl(q, st.hash());
        CotEvent e = CotEvent.create(st.hash(), "b-f-t-r", CotEvent.FILE_SHARE_STALE_SECONDS);
        e.how = "h-e";
        e.hae = 0;
        e.detail.add("fileshare").attr("filename", fileName).attr("senderUrl", url)
                .attr("sizeInBytes", Long.toString(st.size())).attr("sha256", st.hash())
                .attr("senderUid", MissionRoutes.first(missions.callerUid(q), "JTAK-Server")).attr("senderCallsign", MissionRoutes.first(id.name(), "JTAK Server"))
                .attr("name", MissionRoutes.name(m));
        e.detail.add("ackrequest").attr("uid", CotEvent.newUid()).attr("ackrequested", "true").attr("tag", fileName);
        Xml marti = e.detail.add("marti");
        for (String c : contacts) {
            marti.add("dest").attr("uid", c);
        }
        Message offer = new Message(e, null, new LinkedHashSet<>(id.inGroups()));
        offer.author = id;
        offer.everyone = id.admin();
        offer.noCache = true;
        api.server.broker.publish(offer);
        return Response.apiResult("Mission", List.of(missions.missionJson(Api.who(q), m, MissionRoutes.Opts.NONE)));
    }
}
