package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Message;
import org.jtak.core.Missions;
import org.jtak.core.Missions.MissionException;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.store.Files;
import org.jtak.store.History;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The mission API's files and map items, and the ways to download them. */
final class MissionContents {
    private final Api api;
    private final MissionRoutes missions;

    MissionContents(Api api, MissionRoutes missions) {
        this.api = api;
        this.missions = missions;
    }

    Response contentsList(Request q, MissionRoutes.Target t) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> c : Missions.list(missions.load(q, t), "contents")) {
            out.add(missions.contentJson(c));
        }
        return Response.apiResult("MissionContent", out);
    }

    // A mission item for a uid, described from its newest event when there is one.
    Map<String, Object> item(String uid, String creator, CotEvent latest) {
        Map<String, Object> it = Json.map("uid", uid, "creatorUid", creator, "added", Instant.now().toString());
        if (latest != null) {
            fillItem(it, latest);
        }
        return it;
    }

    static void fillItem(Map<String, Object> it, CotEvent e) {
        it.put("type", e.type);
        it.put("callsign", MissionRoutes.first(e.callsign(), Json.str(it, "callsign", "")));
        it.put("lat", e.lat);
        it.put("lon", e.lon);
        Xml icon = e.detail.child("usericon");
        if (icon != null) {
            it.put("iconsetPath", MissionRoutes.first(icon.attr("iconsetpath"), icon.attr("iconsetPath")));
        }
        Xml color = e.detail.child("color");
        if (color != null) {
            it.put("color", MissionRoutes.first(color.attr("argb"), color.attr("value")));
        }
    }

    Response contentsAdd(Request q, MissionRoutes.Target t) throws IOException {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_WRITE");
        Map<String, Object> body;
        try {
            body = Json.parseObject(new String(q.body(4L << 20), java.nio.charset.StandardCharsets.UTF_8));
        } catch (Json.ParseException e) {
            return MissionRoutes.error(400, "expected JSON with hashes and/or uids");
        }
        List<String> hashes = Json.strings(body, "hashes");
        List<String> uids = Json.strings(body, "uids");
        Identity id = Api.who(q);
        for (String h : hashes) {
            if (api.visibleFile(id, h) == null) {
                return MissionRoutes.error(404, "no file with hash " + h);
            }
        }
        String creator = missions.callerUid(q);
        List<Map<String, Object>> newRes = new ArrayList<>();
        List<Map<String, Object>> newItems = new ArrayList<>();
        m = missions.ms().update(MissionRoutes.name(m), x -> {
            List<Map<String, Object>> contents = Missions.list(x, "contents");
            for (String h : hashes) {
                Map<String, Object> res = api.visibleFile(id, h);
                if (res == null) {
                    continue;
                }
                String hash = Json.str(res, "hash", "");
                if (Missions.find(contents, "hash", hash) != null) {
                    continue;
                }
                contents.add(Json.map("uid", Json.str(res, "uid", ""), "hash", hash, "creatorUid", creator,
                        "added", Instant.now().toString()));
                Map<String, Object> ch = Missions.change("ADD_CONTENT", creator, Json.str(res, "uid", ""));
                ch.put("resource", res);
                Missions.addChange(x, ch);
                newRes.add(res);
            }
            for (String uid : uids) {
                if (Missions.item(x, uid) != null) {
                    continue;
                }
                Map<String, Object> it = item(uid, creator, latestVisible(uid, id));
                Missions.list(x, "items").add(it);
                Map<String, Object> ch = Missions.change("ADD_CONTENT", creator, uid);
                ch.put("item", it);
                Missions.addChange(x, ch);
                newItems.add(it);
            }
        });
        for (Map<String, Object> it : newItems) {
            Message c = api.server.broker.latest(Json.str(it, "uid", ""));
            if (c != null && readable(c, id)) {
                missions.ms().setCot(MissionRoutes.name(m), Json.str(it, "uid", ""), c.event.toXmlString());
            }
        }
        for (Map<String, Object> res : newRes) {
            missions.notices.changed(m, "ADD_CONTENT", creator, res, null);
        }
        for (Map<String, Object> it : newItems) {
            missions.notices.changed(m, "ADD_CONTENT", creator, null, it);
        }
        return Response.apiResult("Mission", List.of(missions.missionJson(Api.who(q), m, MissionRoutes.Opts.NONE)));
    }

    Response contentsRemove(Request q, MissionRoutes.Target t) {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_WRITE");
        Identity id = Api.who(q);
        String hash = q.query("hash", "");
        String uid = q.query("uid", "");
        String creator = missions.callerUid(q);
        Map<String, Object>[] removed = MissionRoutes.newPair();
        try {
            m = missions.ms().update(MissionRoutes.name(m), x -> {
                if (!hash.isEmpty()) {
                    List<Map<String, Object>> contents = Missions.list(x, "contents");
                    Map<String, Object> c = Missions.find(contents, "hash", hash.toLowerCase(Locale.ROOT));
                    if (c == null) {
                        c = Missions.find(contents, "uid", hash);
                    }
                    if (c == null) {
                        throw new MissionException(404, "content not found in mission");
                    }
                    missions.checkSharedEntry(id, x, c, true);
                    contents.remove(c);
                    Map<String, Object> res = missions.resourceOf(Json.str(c, "uid", ""), Json.str(c, "hash", ""));
                    removed[0] = res;
                    Map<String, Object> ch = Missions.change("REMOVE_CONTENT", creator, Json.str(res, "uid", ""));
                    ch.put("resource", res);
                    Missions.addChange(x, ch);
                }
                if (!uid.isEmpty()) {
                    Map<String, Object> it = Missions.item(x, uid);
                    if (it == null) {
                        throw new MissionException(404, "content not found in mission");
                    }
                    missions.checkSharedEntry(id, x, it, false);
                    Missions.list(x, "items").remove(it);
                    removed[1] = it;
                    Map<String, Object> ch = Missions.change("REMOVE_CONTENT", creator, uid);
                    ch.put("item", it);
                    Missions.addChange(x, ch);
                }
            });
        } catch (MissionException e) {
            return MissionRoutes.error(e.status, e.getMessage());
        }
        if (removed[1] != null) {
            missions.ms().deleteCot(MissionRoutes.name(m), uid);
            missions.notices.changed(m, "REMOVE_CONTENT", creator, null, removed[1]);
        }
        if (removed[0] != null) {
            missions.notices.changed(m, "REMOVE_CONTENT", creator, removed[0], null);
        }
        return Response.apiResult("Mission", List.of(missions.missionJson(Api.who(q), m, MissionRoutes.Opts.NONE)));
    }

    /** Adds or replaces a file in a mission by uid and tells subscribers. */
    Map<String, Object> putContent(String mission, Map<String, Object> res, String creator) {
        Map<String, Object> m = missions.ms().update(mission, x -> {
            List<Map<String, Object>> contents = Missions.list(x, "contents");
            contents.removeIf(c -> Json.str(res, "uid", "").equals(Json.str(c, "uid", "")));
            contents.add(Json.map("uid", Json.str(res, "uid", ""), "hash", Json.str(res, "hash", ""),
                    "creatorUid", creator, "added", Instant.now().toString()));
            Map<String, Object> ch = Missions.change("ADD_CONTENT", creator, Json.str(res, "uid", ""));
            ch.put("resource", res);
            Missions.addChange(x, ch);
        });
        missions.notices.changed(m, "ADD_CONTENT", creator, res, null);
        return m;
    }

    /** Removes a file from a mission by uid, returning false when it was not there. */
    boolean dropContent(String mission, String uid, String creator) {
        Map<String, Object>[] removed = MissionRoutes.newPair();
        Map<String, Object> m = missions.ms().update(mission, x -> {
            List<Map<String, Object>> contents = Missions.list(x, "contents");
            Map<String, Object> c = Missions.find(contents, "uid", uid);
            if (c != null) {
                contents.remove(c);
                Map<String, Object> res = missions.resourceOf(uid, Json.str(c, "hash", ""));
                removed[0] = res;
                Map<String, Object> ch = Missions.change("REMOVE_CONTENT", creator, uid);
                ch.put("resource", res);
                Missions.addChange(x, ch);
            }
        });
        if (removed[0] != null) {
            missions.notices.changed(m, "REMOVE_CONTENT", creator, removed[0], null);
        }
        return removed[0] != null;
    }

    Response contentsPackage(Request q, MissionRoutes.Target t) throws IOException {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_WRITE");
        Identity id = Api.who(q);
        String creator = missions.callerUid(q);
        Map<String, Object> res = SyncRoutes.store(api.server.files, q, Json.map("name", MissionRoutes.name(m) + ".zip",
                "mimeType", "application/zip", "keywords", List.of("missionpackage"), "tool", "public",
                "submitter", id.name(), "creatorUid", creator, "groups", Json.strings(m, "groups"),
                "uid", CotEvent.newUid(), "package", true));
        m = missions.ms().update(MissionRoutes.name(m), x -> {
            Missions.list(x, "contents").add(Json.map("uid", Json.str(res, "uid", ""), "hash", Json.str(res, "hash", ""),
                    "creatorUid", creator, "added", Instant.now().toString()));
            Map<String, Object> ch = Missions.change("ADD_CONTENT", creator, Json.str(res, "uid", ""));
            ch.put("resource", res);
            Missions.addChange(x, ch);
        });
        missions.notices.changed(m, "ADD_CONTENT", creator, res, null);
        return Response.apiResult("Mission", List.of(missions.missionJson(Api.who(q), m, MissionRoutes.Opts.NONE)));
    }

    Response itemKeywords(Request q, MissionRoutes.Target t, String kind, String key) throws IOException {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_WRITE");
        Identity id = Api.who(q);
        List<String> kws = new ArrayList<>();
        if (q.method.equals("PUT")) {
            kws = MissionSettings.readKeywords(q);
            if (kws == null || kws.isEmpty()) {
                return MissionRoutes.error(400, "empty keywords array");
            }
        }
        List<String> set = kws;
        String creator = missions.callerUid(q);
        try {
            m = missions.ms().update(MissionRoutes.name(m), x -> {
                boolean found = false;
                List<Map<String, Object>> target = Missions.list(x, kind.equals("content") ? "contents" : "items");
                for (Map<String, Object> e : target) {
                    if (key.equals(Json.str(e, "uid", "")) || kind.equals("content") && key.equals(Json.str(e, "hash", ""))) {
                        missions.checkSharedEntry(id, x, e, kind.equals("content"));
                        e.put("keywords", set);
                        found = true;
                    }
                }
                if (!found) {
                    throw new MissionException(404, "not in this mission");
                }
                Missions.addChange(x, Missions.change("CHANGE", creator, key));
            });
        } catch (MissionException e) {
            return MissionRoutes.error(e.status, e.getMessage());
        }
        missions.notices.sendToSubscribers(m, missions.notices.missionEvent(m, "t-x-m-c", "CHANGE", creator), null);
        return Response.empty(200);
    }

    Response cot(Request q, MissionRoutes.Target t) {
        Map<String, Object> m = missions.load(q, t);
        Identity id = Api.who(q);
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><events>");
        for (Map<String, Object> it : Missions.list(m, "items")) {
            String uid = Json.str(it, "uid", "");
            String x = missions.ms().cot(MissionRoutes.name(m), uid);
            if (x == null) {
                CotEvent latest = latestVisible(uid, id);
                x = latest == null ? null : latest.toXmlString();
            }
            if (x != null) {
                b.append(stripDeclaration(x));
            }
        }
        return Response.xml(b.append("</events>").toString());
    }

    // True when the caller's groups may read a live message.
    static boolean readable(Message live, Identity id) {
        return id.admin() || live.everyone || live.readableBy(id);
    }

    // The newest event for a uid that the caller's groups may see, from live traffic or else from history.
    CotEvent latestVisible(String uid, Identity id) {
        Message live = api.server.broker.latest(uid);
        if (live != null && readable(live, id)) {
            return live.event;
        }
        History.Entry stored = api.server.history.latest(uid);
        if (stored != null && Api.visible(id, List.copyOf(stored.groups()), null)) {
            return stored.event();
        }
        return null;
    }

    private static String stripDeclaration(String x) {
        String s = x.strip();
        if (s.startsWith("<?xml")) {
            int end = s.indexOf("?>");
            return end > 0 ? s.substring(end + 2).strip() : s;
        }
        return s;
    }

    Response kml(Request q, MissionRoutes.Target t) {
        Map<String, Object> m = missions.load(q, t);
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<kml xmlns=\"http://www.opengis.net/kml/2.2\"><Document><name>").append(Xml.escape(MissionRoutes.name(m)))
                .append("</name>");
        for (Map<String, Object> it : Missions.list(m, "items")) {
            b.append("<Placemark><name>").append(Xml.escape(MissionRoutes.first(Json.str(it, "callsign", ""), Json.str(it, "uid", ""))))
                    .append("</name><description>").append(Xml.escape(Json.str(it, "type", "")))
                    .append("</description><Point><coordinates>").append(Json.dbl(it, "lon", 0)).append(',')
                    .append(Json.dbl(it, "lat", 0)).append(",0</coordinates></Point></Placemark>");
        }
        b.append("</Document></kml>");
        return Response.bytes(200, "application/vnd.google-earth.kml+xml",
                b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).attachment(MissionRoutes.name(m) + ".kml");
    }

    byte[] archiveBytes(Map<String, Object> m) throws IOException {
        List<Packages.Entry> entries = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (Map<String, Object> c : Missions.list(m, "contents")) {
            Map<String, Object> res = api.server.files.get(Json.str(c, "uid", ""));
            if (res == null) {
                continue;
            }
            String hash = Json.str(res, "hash", "");
            if (!Files.validHash(hash) || !api.server.files.exists(hash)) {
                continue;
            }
            String n = hash.substring(0, 16) + "/" + MissionRoutes.first(SyncRoutes.safeName(Json.str(res, "name", "")), hash);
            entries.add(new Packages.Entry(n, java.nio.file.Files.readAllBytes(api.server.files.blob(hash))));
            names.add(n);
        }
        for (Map<String, Object> it : Missions.list(m, "items")) {
            String uid = Json.str(it, "uid", "");
            String x = missions.ms().cot(MissionRoutes.name(m), uid);
            if (x != null) {
                String n = "cot/" + MissionRoutes.first(SyncRoutes.safeName(uid), "item") + ".cot";
                entries.add(new Packages.Entry(n, x.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                names.add(n);
            }
        }
        List<Packages.Entry> all = new ArrayList<>();
        all.add(new Packages.Entry("MANIFEST/manifest.xml", Packages.manifest(Json.str(m, "guid", ""), MissionRoutes.name(m), false,
                names).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        all.addAll(entries);
        return Packages.zip(all);
    }

    Response archive(Request q, MissionRoutes.Target t) throws IOException {
        Map<String, Object> m = missions.load(q, t);
        return Response.bytes(200, "application/zip", archiveBytes(m)).attachment(MissionRoutes.name(m) + ".zip");
    }
}
