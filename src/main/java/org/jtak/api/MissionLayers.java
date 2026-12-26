package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Missions;
import org.jtak.core.Missions.MissionException;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.util.Json;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** The mission API's data feeds, map layers and folder layers. */
final class MissionLayers {
    private static final List<String> LAYER_TYPES = List.of("GROUP", "UID", "CONTENTS", "MAPLAYER", "ITEM");
    static final List<String> LAYER_FIELDS = List.of("uid", "creatorUid", "name", "description", "type", "url",
            "tileType", "serverParts", "backgroundColor", "tileUpdate", "additionalParameters", "coordinateSystem",
            "version", "layers", "path", "after", "minZoom", "maxZoom", "north", "south", "east", "west", "opacity",
            "defaultLayer", "enabled", "ignoreErrors", "invertYCoordinate");
    private final Api api;
    private final MissionRoutes missions;

    MissionLayers(Api api, MissionRoutes missions) {
        this.api = api;
        this.missions = missions;
    }

    Map<String, Object> feedJson(Map<String, Object> f) {
        List<String> types = Json.strings(f, "filterCotTypes");
        Map<String, Object> out = Json.map("uid", Json.str(f, "uid", ""), "dataFeedUid", Json.str(f, "dataFeedUid", ""),
                "filterCotTypesSerialized", Json.write(types), "filterCotTypes", types);
        if (!Json.str(f, "filterPolygon", "").isEmpty()) {
            out.put("filterPolygon", Json.str(f, "filterPolygon", ""));
        }
        if (!Json.str(f, "filterCallsign", "").isEmpty()) {
            out.put("filterCallsign", Json.str(f, "filterCallsign", ""));
        }
        String feedName = api.server.dataFeedName(Json.str(f, "dataFeedUid", ""));
        if (feedName != null) {
            out.put("name", feedName);
        }
        return out;
    }

    Response feedAdd(Request q, MissionRoutes.Target t) {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_WRITE");
        String feedUid = q.query("dataFeedUid", "").strip();
        Map<String, Object> feedDef = feedUid.isEmpty() ? null : api.server.inputs.find(feedUid, true);
        if (feedDef == null || !feedUid.equals(Json.str(feedDef, "uuid", ""))) {
            return MissionRoutes.error(404, "no data feed with that dataFeedUid");
        }
        Identity caller = Api.who(q);
        List<String> feedGroups = Json.strings(feedDef, "filterGroups");
        if (!caller.admin() && !feedGroups.isEmpty() && feedGroups.stream().noneMatch(caller.allGroups()::contains)) {
            return MissionRoutes.error(403, "you cannot use that data feed");
        }
        Map<String, Object> mf = Json.map("uid", MissionRoutes.first(q.query("uid"), CotEvent.newUid()), "dataFeedUid", feedUid,
                "filterCallsign", q.query("filterCallsign", "").strip());
        String raw = q.query("filterCotTypes", "");
        if (!raw.isEmpty()) {
            List<String> types = new ArrayList<>();
            try {
                Object listed = Json.parse(raw);
                if (listed instanceof List<?> l) {
                    for (Object o : l) {
                        types.add(String.valueOf(o));
                    }
                } else if (listed != null) {
                    return MissionRoutes.error(400, "filterCotTypes must be a list of event types");
                }
            } catch (Json.ParseException e) {
                types = MissionRoutes.splitList(raw);
            }
            mf.put("filterCotTypes", MissionRoutes.uniqueSorted(types));
        }
        List<String> pts = q.query.get("filterPolygon");
        if (pts != null) {
            String polygon = polygonParam(pts);
            if (polygon.isEmpty()) {
                return MissionRoutes.error(400, "filterPolygon needs at least three points written as longitude,latitude");
            }
            mf.put("filterPolygon", polygon);
        }
        String creator = MissionRoutes.first(q.query("creatorUid"), missions.callerUid(q));
        boolean[] added = {false};
        m = missions.ms().update(MissionRoutes.name(m), x -> {
            List<Map<String, Object>> feeds = Missions.list(x, "feeds");
            if (Missions.find(feeds, "uid", Json.str(mf, "uid", "")) == null) {
                feeds.add(mf);
                Map<String, Object> ch = Missions.change("CREATE_DATA_FEED", creator, Json.str(mf, "uid", ""));
                ch.put("feed", mf);
                Missions.addChange(x, ch);
                added[0] = true;
            }
        });
        if (added[0]) {
            missions.notices.notifyFeedChange(m, "CREATE_DATA_FEED", creator, mf);
            missions.fed.feed(m, mf, "create");
        }
        return Response.apiResult("MissionFeed", feedJson(mf));
    }

    Response feedDelete(Request q, MissionRoutes.Target t, String uid) {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_WRITE");
        String creator = MissionRoutes.first(q.query("creatorUid"), missions.callerUid(q));
        Map<String, Object>[] removed = MissionRoutes.newPair();
        m = missions.ms().update(MissionRoutes.name(m), x -> {
            List<Map<String, Object>> feeds = Missions.list(x, "feeds");
            Map<String, Object> f = Missions.find(feeds, "uid", uid);
            if (f != null) {
                feeds.remove(f);
                removed[0] = f;
                Map<String, Object> ch = Missions.change("DELETE_DATA_FEED", creator, uid);
                ch.put("feed", f);
                Missions.addChange(x, ch);
            }
        });
        if (removed[0] == null) {
            return MissionRoutes.error(404, "that feed is not in the mission");
        }
        missions.notices.notifyFeedChange(m, "DELETE_DATA_FEED", creator, removed[0]);
        missions.fed.feed(m, removed[0], "delete");
        return Response.empty(200);
    }

    static String polygonParam(List<String> points) {
        List<String> clean = new ArrayList<>();
        for (String p : points) {
            for (String part : p.split(";")) {
                String s = part.strip().replace(" ", "");
                if (!s.isEmpty()) {
                    clean.add(s);
                }
            }
        }
        if (clean.size() < 3) {
            return "";
        }
        for (String p : clean) {
            String[] xy = p.split(",");
            if (xy.length != 2) {
                return "";
            }
            try {
                Double.parseDouble(xy[0]);
                Double.parseDouble(xy[1]);
            } catch (NumberFormatException e) {
                return "";
            }
        }
        if (!clean.getFirst().equals(clean.getLast())) {
            clean.add(clean.getFirst());
        }
        List<String> out = new ArrayList<>();
        for (String p : clean) {
            out.add(p.replaceFirst(",", " "));
        }
        return String.join(",", out);
    }

    Response mapLayerSave(Request q, MissionRoutes.Target t) throws IOException {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_WRITE");
        Map<String, Object> raw;
        try {
            raw = Json.parseObject(new String(q.body(1 << 20), java.nio.charset.StandardCharsets.UTF_8));
        } catch (Json.ParseException e) {
            return MissionRoutes.error(400, "expected a MapLayer in JSON");
        }
        Map<String, Object> l = new LinkedHashMap<>();
        for (String f : LAYER_FIELDS) {
            if (raw.get(f) != null) {
                l.put(f, raw.get(f));
            }
        }
        String nm = Json.str(l, "name", "").strip();
        if (nm.isEmpty() || nm.length() > MissionRoutes.MAX_NAME_CHARS || Json.str(l, "type", "").isEmpty()) {
            return MissionRoutes.error(400, "a map layer needs a name and a type");
        }
        String url = Json.str(l, "url", "");
        if (!url.isEmpty() && !url.matches("(?i)^(https?|file)://.*")) {
            return MissionRoutes.error(400, "a map layer url must start with http, https or file");
        }
        String creator = MissionRoutes.first(q.query("creatorUid"), missions.callerUid(q));
        boolean update = q.method.equals("PUT");
        if (!update && Json.str(l, "uid", "").isEmpty()) {
            l.put("uid", CotEvent.newUid());
        }
        l.putIfAbsent("creatorUid", creator);
        for (String f : List.of("defaultLayer", "enabled", "ignoreErrors", "invertYCoordinate")) {
            l.put(f, Json.bool(l, f, false));
        }
        boolean[] found = {false};
        boolean[] existed = {false};
        String now = Missions.iso(Instant.now());
        m = missions.ms().update(MissionRoutes.name(m), x -> {
            List<Map<String, Object>> layers = Missions.list(x, "mapLayers");
            Map<String, Object> old = Missions.find(layers, "uid", Json.str(l, "uid", ""));
            if (update && old == null) {
                return;
            }
            l.put("modifiedTime", now);
            existed[0] = old != null;
            if (old != null) {
                l.put("createTime", Json.str(old, "createTime", now));
                layers.set(layers.indexOf(old), l);
            } else {
                l.put("createTime", now);
                layers.add(l);
            }
            Map<String, Object> ch = Missions.change("ADD_CONTENT", creator, Json.str(l, "uid", ""));
            ch.put("mapLayer", l);
            Missions.addChange(x, ch);
            found[0] = true;
        });
        if (!found[0]) {
            return MissionRoutes.error(404, "no map layer with that uid in the mission");
        }
        missions.notices.notifyMapLayerChange(m, "ADD_CONTENT", creator, l);
        missions.fed.mapLayer(m, l, creator, existed[0] ? "UPDATE_MAPLAYER" : "ADD_MAPLAYER_TO_MISSION");
        return Response.apiResult("MapLayer", l);
    }

    Response mapLayerDelete(Request q, MissionRoutes.Target t, String uid) {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_WRITE");
        String creator = MissionRoutes.first(q.query("creatorUid"), missions.callerUid(q));
        Map<String, Object>[] removed = MissionRoutes.newPair();
        m = missions.ms().update(MissionRoutes.name(m), x -> {
            List<Map<String, Object>> layers = Missions.list(x, "mapLayers");
            Map<String, Object> l = Missions.find(layers, "uid", uid);
            if (l != null) {
                layers.remove(l);
                removed[0] = l;
                Map<String, Object> ch = Missions.change("REMOVE_CONTENT", creator, uid);
                ch.put("mapLayer", l);
                Missions.addChange(x, ch);
            }
        });
        if (removed[0] == null) {
            return MissionRoutes.error(404, "no map layer with that uid in the mission");
        }
        missions.notices.notifyMapLayerChange(m, "REMOVE_CONTENT", creator, removed[0]);
        missions.fed.mapLayer(m, removed[0], creator, "REMOVE_MAPLAYER_FROM_MISSION");
        return Response.empty(200);
    }

    private static Map<String, Object> layerJson(Map<String, Object> l, List<Map<String, Object>> all) {
        Map<String, Object> out = Json.map("uid", Json.str(l, "uid", ""), "name", Json.str(l, "name", ""),
                "type", Json.str(l, "type", ""));
        String uid = Json.str(l, "uid", "");
        if (!Json.str(l, "parent", "").isEmpty()) {
            out.put("parentUid", Json.str(l, "parent", ""));
        }
        List<Map<String, Object>> kids = new ArrayList<>();
        for (Map<String, Object> c : all) {
            if (uid.equals(Json.str(c, "parent", ""))) {
                kids.add(layerJson(c, all));
            }
        }
        if (!kids.isEmpty()) {
            out.put("mission_layers", kids);
        }
        return out;
    }

    private static void moveLayer(List<Map<String, Object>> list, Map<String, Object> l, String after) {
        String uid = Json.str(l, "uid", "");
        list.removeIf(x -> uid.equals(Json.str(x, "uid", "")));
        int pos = -1;
        for (int k = 0; k < list.size(); k++) {
            if (Json.str(list.get(k), "uid", "").equals(after)) {
                pos = k;
            }
        }
        if (pos >= 0) {
            list.add(pos + 1, l);
            return;
        }
        String parent = Json.str(l, "parent", "");
        for (int k = 0; k < list.size(); k++) {
            if (parent.equals(Json.str(list.get(k), "parent", ""))) {
                list.add(k, l);
                return;
            }
        }
        list.add(l);
    }

    private static Set<String> descendants(List<Map<String, Object>> list, String uid) {
        Set<String> out = new HashSet<>(Set.of(uid));
        for (boolean changed = true; changed; ) {
            changed = false;
            for (Map<String, Object> l : list) {
                if (!out.contains(Json.str(l, "uid", "")) && out.contains(Json.str(l, "parent", ""))) {
                    out.add(Json.str(l, "uid", ""));
                    changed = true;
                }
            }
        }
        return out;
    }

    Response layers(Request q, MissionRoutes.Target t, List<String> seg) {
        Map<String, Object> m = missions.load(q, t);
        boolean read = q.method.equals("GET") || q.method.equals("HEAD");
        List<Map<String, Object>> all = Missions.list(m, "layers");
        if (read) {
            if (!seg.isEmpty()) {
                Map<String, Object> l = Missions.find(all, "uid", seg.get(0));
                return l == null ? MissionRoutes.error(404, "layer not found") : Response.apiResult("MissionLayer", layerJson(l, all));
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> l : all) {
                if (Json.str(l, "parent", "").isEmpty()) {
                    out.add(layerJson(l, all));
                }
            }
            return Response.apiResult("MissionLayer", out);
        }
        missions.require(q, m, "MISSION_WRITE");
        String creator = missions.callerUid(q);
        Map<String, Object>[] made = MissionRoutes.newPair();
        try {
            m = missions.ms().update(MissionRoutes.name(m), x -> {
                List<Map<String, Object>> list = Missions.list(x, "layers");
                if (q.method.equals("PUT") && seg.isEmpty()) {
                    String typ = q.query("type", "").toUpperCase(Locale.ROOT);
                    String nm = q.query("name", "").strip();
                    if (nm.isEmpty() || !LAYER_TYPES.contains(typ)) {
                        throw new MissionException(400, "name and a type of GROUP, UID, CONTENTS, MAPLAYER or ITEM are required");
                    }
                    String uid = MissionRoutes.first(q.query("uid"), CotEvent.newUid());
                    if (Missions.find(list, "uid", uid) != null) {
                        throw new MissionException(400, "a layer with that uid already exists");
                    }
                    String parent = q.query("parentUid", "");
                    if (!parent.isEmpty() && Missions.find(list, "uid", parent) == null) {
                        throw new MissionException(400, "parent layer not found");
                    }
                    Map<String, Object> l = Json.map("uid", uid, "name", nm, "type", typ, "parent", parent,
                            "creatorUid", creator, "created", Instant.now().toString());
                    moveLayer(list, l, q.query("afterUid"));
                    made[0] = l;
                } else if (q.method.equals("PUT") && seg.size() == 1 && seg.get(0).equals("parent")) {
                    String parent = q.query("parentUid", "");
                    if (!parent.isEmpty() && Missions.find(list, "uid", parent) == null) {
                        throw new MissionException(400, "parent layer not found");
                    }
                    String after = q.query("afterUid");
                    for (String uid : q.query.getOrDefault("layerUid", List.of())) {
                        Map<String, Object> l = Missions.find(list, "uid", uid);
                        if (l == null) {
                            throw new MissionException(400, "layer " + uid + " not found");
                        }
                        if (descendants(list, uid).contains(parent)) {
                            throw new MissionException(400, "a layer cannot be moved under itself");
                        }
                        l.put("parent", parent);
                        moveLayer(list, l, after);
                        after = uid;
                    }
                } else if (q.method.equals("PUT") && seg.size() == 2 && seg.get(1).equals("name")) {
                    Map<String, Object> l = Missions.find(list, "uid", seg.get(0));
                    String nm = q.query("name", "").strip();
                    if (l == null || nm.isEmpty()) {
                        throw new MissionException(400, "layer not found or empty name");
                    }
                    l.put("name", nm);
                } else if (q.method.equals("PUT") && seg.size() == 2 && seg.get(1).equals("position")) {
                    Map<String, Object> l = Missions.find(list, "uid", seg.get(0));
                    if (l == null) {
                        throw new MissionException(400, "layer not found");
                    }
                    moveLayer(list, l, q.query("afterUid"));
                } else if (q.method.equals("DELETE") && seg.isEmpty()) {
                    Set<String> remove = new HashSet<>();
                    for (String uid : q.query.getOrDefault("uid", List.of())) {
                        remove.addAll(descendants(list, uid));
                    }
                    list.removeIf(l -> remove.contains(Json.str(l, "uid", "")));
                } else {
                    throw new MissionException(404, "not found");
                }
                Missions.addChange(x, Missions.change("CHANGE", creator, null));
            });
        } catch (MissionException e) {
            return MissionRoutes.error(e.status, e.getMessage());
        }
        missions.notices.sendToSubscribers(m, missions.notices.missionEvent(m, "t-x-m-c", "CHANGE", creator));
        if (made[0] != null) {
            return Response.apiResult("MissionLayer", layerJson(made[0], Missions.list(m, "layers")));
        }
        return Response.empty(200);
    }
}
