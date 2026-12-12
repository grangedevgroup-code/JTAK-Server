package org.jtak.api;

import org.jtak.Config;
import org.jtak.auth.Bcrypt;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.core.Missions;
import org.jtak.core.Missions.MissionException;
import org.jtak.cot.CotEvent;
import org.jtak.http.HttpException;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.Files;
import org.jtak.store.History;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static org.jtak.api.Api.USER;

/** The Marti mission API: data sync missions, subscriptions, roles, contents, logs, layers and invitations. */
final class MissionRoutes {
    // Mission, keyword and layer names may be up to 255 characters, the limit TAK clients use.
    static final int MAX_NAME_CHARS = 255;
    private static final int DEFAULT_PAGE_SIZE = 10;
    private static final int MAX_PAGE_SIZE = 500;
    private static final Logger LOG = Logger.getLogger(MissionRoutes.class.getName());
    private static final List<String> LAYER_TYPES = List.of("GROUP", "UID", "CONTENTS", "MAPLAYER", "ITEM");
    private static final List<String> INVITE_TYPES = List.of("clientuid", "callsign", "username", "group", "team");
    private final Api api;
    private final ExCheckRoutes excheck;

    private final MissionFederation fed;

    MissionRoutes(Api api) {
        this.api = api;
        this.excheck = new ExCheckRoutes(api, this);
        this.fed = new MissionFederation(api, this);
        api.server.federation.rol().app(fed);
        api.server.broker.addListener(this::onMessage);
    }

    void register(Router r) {
        r.add("*", "/Marti/api/missions/{path*}", USER, this::dispatch);
        r.add("GET", "/Marti/api/pagedmissions", USER, this::paged);
        r.add("GET", "/api/missions", Api.SIGNED_IN, this::dashList);
        r.add("POST", "/api/missions", Api.SIGNED_IN, this::dashCreate);
        r.add("GET", "/api/missions/{name}", Api.SIGNED_IN, this::dashGet);
        r.add("DELETE", "/api/missions/{name}", Api.SIGNED_IN, this::dashDelete);
        excheck.register(r);
        new CiTrapRoutes(api, this).register(r);
    }

    Missions ms() {
        return api.server.missions;
    }

    /** The mission a request names, by name or by guid. */
    record Target(String name, String guid) {
    }

    private Response dispatch(Request q) throws Exception {
        String path = q.param("path");
        List<String> seg = path == null || path.isEmpty() ? List.of() : Arrays.asList(path.split("/"));
        try {
            return route(q, seg);
        } catch (MissionException e) {
            return Response.text(e.status, e.getMessage());
        }
    }

    private Response route(Request q, List<String> seg) throws Exception {
        String method = q.method;
        boolean read = method.equals("GET") || method.equals("HEAD");
        boolean write = method.equals("PUT") || method.equals("POST");
        if (seg.isEmpty()) {
            if (read) {
                return list(q);
            }
            if (method.equals("DELETE")) {
                return deleteByQuery(q);
            }
            return unknown();
        }
        String s0 = seg.get(0);
        if (seg.size() == 1 && s0.equals("invitations") && read) {
            return invitations(q, null);
        }
        if (seg.size() == 3 && s0.equals("all") && seg.get(1).equals("subscriptions") && seg.get(2).equals("guid")) {
            return allSubscriptionsGuid(q);
        }
        if (seg.size() == 2 && s0.equals("all")) {
            return switch (seg.get(1)) {
                case "invitations" -> invitations(q, null);
                case "subscriptions" -> allSubscriptions(q);
                case "logs" -> allLogs(q);
                default -> unknown();
            };
        }
        if (seg.size() == 1 && s0.equalsIgnoreCase(ExCheckRoutes.TEMPLATES) && read) {
            excheck.ensureTemplates();
            return get(q, new Target(ExCheckRoutes.TEMPLATES, null));
        }
        if (seg.size() >= 2 && s0.equals("logs") && seg.get(1).equals("entries")) {
            if (seg.size() == 2 && write) {
                return logCreate(q);
            }
            if (seg.size() == 3 && read) {
                return logGet(q, seg.get(2));
            }
            if (seg.size() == 3 && method.equals("DELETE")) {
                return logDelete(q, seg.get(2));
            }
            return unknown();
        }
        Target t;
        List<String> rest;
        if (s0.equals("guid")) {
            if (seg.size() < 2) {
                return unknown();
            }
            Map<String, Object> byGuid = ms().byGuid(seg.get(1));
            t = new Target(byGuid == null ? null : Json.str(byGuid, "name", null), seg.get(1));
            rest = seg.subList(2, seg.size());
        } else {
            t = new Target(s0, null);
            rest = seg.subList(1, seg.size());
        }
        String action = rest.isEmpty() ? "" : rest.get(0);
        switch (action) {
            case "" -> {
                if (read) {
                    return get(q, t);
                }
                if (write) {
                    return t.guid() != null ? unknown() : create(q, t.name());
                }
                if (method.equals("DELETE")) {
                    return delete(q, t);
                }
                return unknown();
            }
            case "subscription" -> {
                if (method.equals("POST")) {
                    String body = q.bodyText().strip();
                    if (body.startsWith("[")) {
                        return setSubscriptionRoles(q, t, body);
                    }
                }
                if (write) {
                    return subscribe(q, t);
                }
                if (read) {
                    return subscription(q, t);
                }
                if (method.equals("DELETE")) {
                    return unsubscribe(q, t);
                }
                return unknown();
            }
            case "subscriptions" -> {
                return rest.size() == 2 && rest.get(1).equals("roles") ? roles(q, t) : subscriptions(q, t);
            }
            case "role" -> {
                return method.equals("PUT") ? setRole(q, t) : myRole(q, t);
            }
            case "contents" -> {
                if (rest.size() == 2 && rest.get(1).equals("missionpackage") && write) {
                    return contentsPackage(q, t);
                }
                if (write) {
                    return contentsAdd(q, t);
                }
                if (method.equals("DELETE")) {
                    return contentsRemove(q, t);
                }
                return read ? contentsList(q, t) : unknown();
            }
            case "changes" -> {
                return changes(q, t);
            }
            case "cot" -> {
                return cot(q, t);
            }
            case "log" -> {
                return logs(q, t);
            }
            case "kml" -> {
                return kml(q, t);
            }
            case "archive" -> {
                return archive(q, t);
            }
            case "keywords" -> {
                return keywords(q, t, rest.size() == 2 ? rest.get(1) : null);
            }
            case "password" -> {
                return password(q, t);
            }
            case "expiration" -> {
                return expiration(q, t);
            }
            case "invite" -> {
                if (rest.size() == 3) {
                    return method.equals("DELETE") ? uninvite(q, t, rest.get(1), rest.get(2))
                            : invite(q, t, rest.get(1), rest.get(2));
                }
                return method.equals("POST") ? invite(q, t, null, null) : unknown();
            }
            case "invitations" -> {
                return invitations(q, t);
            }
            case "contacts" -> {
                return contacts(q, t);
            }
            case "parent" -> {
                if (rest.size() == 3 && rest.get(1).equals("guid") && method.equals("PUT")) {
                    Map<String, Object> p = ms().byGuid(rest.get(2));
                    return setParent(q, t, p == null ? rest.get(2) : Json.str(p, "name", ""));
                }
                if (rest.size() == 2) {
                    return setParent(q, t, rest.get(1));
                }
                if (method.equals("DELETE")) {
                    return setParent(q, t, null);
                }
                return parent(q, t);
            }
            case "children" -> {
                return children(q, t);
            }
            case "externaldata" -> {
                String id = rest.size() >= 2 ? rest.get(1) : null;
                if (rest.size() == 3 && rest.get(2).equals("change") && method.equals("POST")) {
                    return externalDataChanged(q, t, id);
                }
                return rest.size() > 2 ? unknown() : externalData(q, t, id);
            }
            case "feed", "feeds" -> {
                if (rest.size() == 1 && write) {
                    return feedAdd(q, t);
                }
                if (rest.size() == 2 && method.equals("DELETE")) {
                    return feedDelete(q, t, rest.get(1));
                }
                if (rest.size() == 1 && read) {
                    Map<String, Object> m = load(q, t);
                    List<Map<String, Object>> out = new ArrayList<>();
                    for (Map<String, Object> f : Missions.list(m, "feeds")) {
                        out.add(feedJson(f));
                    }
                    return Response.apiResult("MissionFeed", out);
                }
                return unknown();
            }
            case "maplayers" -> {
                if (rest.size() == 1 && write) {
                    return mapLayerSave(q, t);
                }
                if (rest.size() == 2 && method.equals("DELETE")) {
                    return mapLayerDelete(q, t, rest.get(1));
                }
                if (rest.size() == 1 && read) {
                    return Response.apiResult("MapLayer", Missions.list(load(q, t), "mapLayers"));
                }
                return unknown();
            }
            case "properties" -> {
                return properties(q, t, rest.size() == 2 ? rest.get(1) : null);
            }
            case "layers" -> {
                return layers(q, t, rest.subList(1, rest.size()));
            }
            case "copy" -> {
                return write ? copy(q, t) : unknown();
            }
            case "send" -> {
                return write ? send(q, t) : unknown();
            }
            case "token" -> {
                return token(q, t);
            }
            case "content", "uid" -> {
                if (rest.size() == 3 && rest.get(2).equals("keywords")
                        && (method.equals("PUT") || method.equals("DELETE"))) {
                    return itemKeywords(q, t, action, rest.get(1));
                }
                return unknown();
            }
            default -> {
                return unknown();
            }
        }
    }

    private static Response unknown() {
        return Response.text(404, "not found");
    }

    private static Response error(int status, String msg) {
        return Response.json(status, Json.map("error", msg));
    }

    private static Response created(Response r) {
        r.status = 201;
        return r;
    }

    private static boolean bool(Request q, String name) {
        return "true".equalsIgnoreCase(q.query(name, ""));
    }

    private static boolean has(Request q, String name) {
        return q.query.containsKey(name);
    }

    private static String first(String... v) {
        for (String s : v) {
            if (s != null && !s.isEmpty()) {
                return s;
            }
        }
        return "";
    }

    static List<String> splitList(String v) {
        List<String> out = new ArrayList<>();
        if (v != null) {
            for (String p : v.split(",")) {
                if (!p.isBlank()) {
                    out.add(p.strip());
                }
            }
        }
        return out;
    }

    private static List<String> uniqueSorted(List<String> in) {
        return new ArrayList<>(new java.util.TreeSet<>(in));
    }


    private static boolean validName(String n) {
        return n != null
                && !n.isBlank()
                && n.length() <= MAX_NAME_CHARS
                && n.chars().noneMatch(c -> c == 0 || c == '\r' || c == '\n');
    }

    // Access rules.

    private Map<String, Object> missionToken(Request q) {
        String h = q.header("authorization");
        if (h != null && h.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return ms().parseToken(h.substring(7));
        }
        return null;
    }

    String callerUid(Request q) {
        Map<String, Object> tok = missionToken(q);
        if (tok != null && !Json.str(tok, "sub", "").isEmpty()) {
            return Json.str(tok, "sub", "");
        }
        return first(q.query("creatorUid"), q.query("CreatorUid"), q.query("clientUid"), q.query("uid"));
    }

    // True when the caller made this subscription, as its user name or a mission token for its device and user shows.
    private boolean ownSubscription(Request q, Map<String, Object> m, Map<String, Object> sub) {
        Identity id = Api.who(q);
        Map<String, Object> tok = missionToken(q);
        String user = Json.str(sub, "username", "");
        boolean tokenFits = tok != null && !user.isEmpty()
                && Json.str(tok, "sub", "").equals(Json.str(sub, "clientUid", ""))
                && Json.str(tok, "SUB_USER", "").equalsIgnoreCase(user)
                && Json.str(tok, "MISSION_GUID", "").equals(Json.str(m, "guid", ""));
        return tokenFits || !id.anonymous() && !user.isEmpty() && id.name().equalsIgnoreCase(user);
    }

    // The caller's own subscription for this device, or null.
    private Map<String, Object> ownSub(Request q, Map<String, Object> m, String uid) {
        for (Map<String, Object> s : Missions.list(m, "subs")) {
            if (uid.equals(Json.str(s, "clientUid", "")) && ownSubscription(q, m, s)) {
                return s;
            }
        }
        return null;
    }

    // The caller's subscription for this device, where anonymous callers share the one anonymous name.
    private Map<String, Object> callerSub(Request q, Map<String, Object> m, String uid) {
        Map<String, Object> own = ownSub(q, m, uid);
        if (own != null) {
            return own;
        }
        String name = Api.who(q).name();
        for (Map<String, Object> s : Missions.list(m, "subs")) {
            if (uid.equals(Json.str(s, "clientUid", "")) && name.equalsIgnoreCase(Json.str(s, "username", ""))) {
                return s;
            }
        }
        return null;
    }

    // True when the caller may see this subscription, which a shared container mission shows only to its maker.
    private boolean showsSubscription(Request q, Map<String, Object> m, Map<String, Object> sub) {
        return !sharedContainer(m) || Api.who(q).admin() || ownSubscription(q, m, sub);
    }

    /** The caller's role in a mission, or an empty string when the caller has none. */
    String callerRole(Request q, Map<String, Object> m) {
        Identity id = Api.who(q);
        if (id != null && id.admin()) {
            return Missions.OWNER;
        }
        Map<String, Object> sub = ownSub(q, m, callerUid(q));
        if (sub != null) {
            return Missions.normalizeRole(Json.str(sub, "role", ""));
        }
        if (id != null && !id.anonymous()) {
            for (Map<String, Object> s : Missions.list(m, "subs")) {
                if (id.name().equals(Json.str(s, "username", "")) && Missions.OWNER.equals(Json.str(s, "role", ""))) {
                    return Missions.OWNER;
                }
            }
            if (id.name().equals(Json.str(m, "creatorUser", ""))) {
                return Missions.OWNER;
            }
        }
        Map<String, Object> tok = missionToken(q);
        if (tok != null && Json.str(tok, "MISSION_GUID", "").equals(Json.str(m, "guid", ""))) {
            return Missions.normalizeRole(Json.str(m, "defaultRole", ""));
        }
        if (Json.bool(m, "inviteOnly", false) || !Json.str(m, "passwordHash", "").isEmpty()) {
            return "";
        }
        return Missions.normalizeRole(Json.str(m, "defaultRole", ""));
    }

    void require(Request q, Map<String, Object> m, String permission) {
        if (!Missions.allows(callerRole(q, m), permission)) {
            throw new HttpException(403, "your mission role does not allow " + permission);
        }
    }

    static boolean visible(Identity id, Map<String, Object> m) {
        return Api.visible(id, Json.strings(m, "groups"), Json.str(m, "creatorUser", ""));
    }

    Map<String, Object> load(Request q, Target t) {
        if (t.guid() == null && CiTrapRoutes.TOOL.equalsIgnoreCase(t.name())) {
            ensureReportContainer();
        }
        Map<String, Object> m = t.guid() != null ? ms().byGuid(t.guid()) : ms().get(t.name());
        if (m == null && t.guid() == null) {
            m = ms().byGuid(t.name());
        }
        if (m == null) {
            throw new HttpException(404, "mission not found");
        }
        if (!visible(Api.who(q), m)) {
            throw new HttpException(403, "you are not in a group that can see this mission");
        }
        return sharedContainer(m) ? visibleCopy(Api.who(q), m) : m;
    }

    // A copy of a shared container mission holding only the files, and changes to files, the viewer may see.
    private Map<String, Object> visibleCopy(Identity viewer, Map<String, Object> m) {
        Map<String, Object> copy = Json.parseObject(Json.write(m));
        Missions.list(copy, "contents").removeIf(c -> !showsFile(viewer, copy,
                resourceOf(Json.str(c, "uid", ""), Json.str(c, "hash", ""))));
        Missions.list(copy, "items").removeIf(it -> !showsItem(viewer, copy, Json.str(it, "uid", "")));
        Missions.list(copy, "changes").removeIf(c -> {
            Map<String, Object> res = Json.obj(c, "resource");
            Map<String, Object> it = Json.obj(c, "item");
            boolean hiddenFile = !res.isEmpty()
                    && !showsFile(viewer, copy, resourceOf(Json.str(res, "uid", ""), Json.str(res, "hash", "")));
            boolean hiddenItem = !it.isEmpty() && !showsItem(viewer, copy, Json.str(it, "uid", ""));
            return hiddenFile || hiddenItem;
        });
        return copy;
    }

    static String name(Map<String, Object> m) {
        return Json.str(m, "name", "");
    }

    private Config.MissionPolicy policy() {
        return api.config().missionPolicy();
    }

    List<String> identityGroups(Identity id) {
        return api.writeGroups(id);
    }

    // JSON views.

    static Map<String, Object> itemJson(Map<String, Object> it) {
        return Json.map("keywords", Json.strings(it, "keywords"), "data", Json.str(it, "uid", ""),
                "timestamp", Missions.isoOf(Json.str(it, "added", "")), "creatorUid", Json.str(it, "creatorUid", ""),
                "details", Json.map("type", Json.str(it, "type", ""), "callsign", Json.str(it, "callsign", ""),
                        "iconsetPath", Json.str(it, "iconsetPath", ""), "color", Json.str(it, "color", ""),
                        "location", Json.map("lat", Json.dbl(it, "lat", 0), "lon", Json.dbl(it, "lon", 0))));
    }

    private Map<String, Object> resourceOf(String uid, String hash) {
        Map<String, Object> res = api.server.files.get(uid);
        if (res == null) {
            res = api.server.files.get(hash);
        }
        return res != null ? res : Json.map("uid", uid, "hash", hash);
    }

    private Map<String, Object> contentJson(Map<String, Object> c) {
        Map<String, Object> out = Json.map("data", SyncRoutes.resource(resourceOf(Json.str(c, "uid", ""),
                Json.str(c, "hash", ""))), "timestamp", Missions.isoOf(Json.str(c, "added", "")),
                "creatorUid", Json.str(c, "creatorUid", ""));
        List<String> kw = Json.strings(c, "keywords");
        if (!kw.isEmpty()) {
            out.put("keywords", kw);
        }
        return out;
    }

    private Map<String, Object> changeJson(Map<String, Object> m, Map<String, Object> c) {
        Map<String, Object> out = Json.map("isFederatedChange", false, "type", Json.str(c, "type", ""),
                "contentUid", Json.str(c, "contentUid", ""), "missionName", name(m),
                "missionGuid", Json.str(m, "guid", ""), "timestamp", Missions.isoOf(Json.str(c, "timestamp", "")),
                "creatorUid", Json.str(c, "creatorUid", ""),
                "serverTime", Missions.isoOf(Json.str(c, "timestamp", "")));
        Map<String, Object> res = Json.obj(c, "resource");
        if (!res.isEmpty()) {
            out.put("contentResource", SyncRoutes.resource(res));
            out.put("contentHash", Json.str(res, "hash", ""));
        }
        Map<String, Object> it = Json.obj(c, "item");
        if (!it.isEmpty()) {
            out.put("details", itemJson(it).get("details"));
        }
        Map<String, Object> feed = Json.obj(c, "feed");
        if (!feed.isEmpty()) {
            out.put("missionFeed", feedJson(feed));
        }
        Map<String, Object> layer = Json.obj(c, "mapLayer");
        if (!layer.isEmpty()) {
            out.put("mapLayer", layer);
        }
        return out;
    }

    private static Map<String, Object> logJson(Map<String, Object> m, Map<String, Object> l) {
        return Json.map("id", Json.str(l, "id", ""), "content", Json.str(l, "content", ""),
                "creatorUid", Json.str(l, "creatorUid", ""), "entryUid", Json.str(l, "id", ""),
                "missionNames", List.of(name(m)), "servertime", Missions.isoOf(Json.str(l, "servertime", "")),
                "dtg", Missions.isoOf(Json.str(l, "dtg", "")), "created", Missions.isoOf(Json.str(l, "created", "")),
                "contentHashes", Json.strings(l, "contentHashes"), "keywords", Json.strings(l, "keywords"));
    }

    private Map<String, Object> feedJson(Map<String, Object> f) {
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

    /** Which parts of a mission to include in its JSON. */
    private record Opts(boolean changes, boolean logs, Instant since, Instant until) {
        static final Opts NONE = new Opts(false, false, null, null);
    }

    private static boolean inWindow(String ts, Instant since, Instant until) {
        if (since == null && until == null) {
            return true;
        }
        Instant t;
        try {
            t = Instant.parse(ts);
        } catch (java.time.format.DateTimeParseException e) {
            return true;
        }
        return (since == null || !t.isBefore(since)) && (until == null || !t.isAfter(until));
    }

    // True for the missions every group shares to hold their own ExCheck templates or incident reports.
    static boolean sharedContainer(Map<String, Object> m) {
        String n = name(m);
        return n.equalsIgnoreCase(ExCheckRoutes.TEMPLATES) || n.equalsIgnoreCase(CiTrapRoutes.TOOL);
    }

    // True when the viewer may see a file that a shared container mission lists.
    private boolean showsFile(Identity viewer, Map<String, Object> m, Map<String, Object> res) {
        return !sharedContainer(m) || Api.visible(viewer, Json.strings(res, "groups"), Json.str(res, "submitter", ""));
    }

    // Refuses a change to a shared container entry that the caller may not see or, for a file, did not submit.
    private void checkSharedEntry(Identity id, Map<String, Object> m, Map<String, Object> entry, boolean file) {
        if (!sharedContainer(m)) {
            return;
        }
        if (!file) {
            if (!showsItem(id, m, Json.str(entry, "uid", ""))) {
                throw new MissionException(404, "content not found in mission");
            }
            return;
        }
        Map<String, Object> res = resourceOf(Json.str(entry, "uid", ""), Json.str(entry, "hash", ""));
        if (!showsFile(id, m, res)) {
            throw new MissionException(404, "content not found in mission");
        }
        if (!Api.mayChangeFile(id, res)) {
            throw new MissionException(403, "only the submitter or an administrator can change this file");
        }
    }

    // True when the viewer may see an item that a shared container mission lists, judged by the item's own reports.
    private boolean showsItem(Identity viewer, Map<String, Object> m, String uid) {
        return !sharedContainer(m) || viewer.admin() || latestVisible(uid, viewer) != null;
    }

    Map<String, Object> missionJson(Identity viewer, Map<String, Object> m, Opts o) {
        List<Map<String, Object>> uids = new ArrayList<>();
        for (Map<String, Object> it : Missions.list(m, "items")) {
            if (showsItem(viewer, m, Json.str(it, "uid", ""))) {
                uids.add(itemJson(it));
            }
        }
        List<Map<String, Object>> contents = new ArrayList<>();
        for (Map<String, Object> c : Missions.list(m, "contents")) {
            if (showsFile(viewer, m, resourceOf(Json.str(c, "uid", ""), Json.str(c, "hash", "")))) {
                contents.add(contentJson(c));
            }
        }
        List<Map<String, Object>> feeds = new ArrayList<>();
        for (Map<String, Object> f : Missions.list(m, "feeds")) {
            feeds.add(feedJson(f));
        }
        Map<String, Object> out = Json.map("name", name(m), "description", Json.str(m, "description", ""),
                "chatRoom", Json.str(m, "chatRoom", ""), "baseLayer", Json.str(m, "baseLayer", ""),
                "bbox", Json.str(m, "bbox", ""), "path", Json.str(m, "path", ""),
                "classification", Json.str(m, "classification", ""), "tool", first(Json.str(m, "tool", ""), "public"),
                "keywords", Json.strings(m, "keywords"), "creatorUid", Json.str(m, "creatorUid", ""),
                "createTime", Missions.isoOf(Json.str(m, "created", "")),
                "externalData", Missions.list(m, "externalData"),
                "feeds", feeds, "mapLayers", Missions.list(m, "mapLayers"),
                "defaultRole", Missions.roleJson(Json.str(m, "defaultRole", "")),
                "inviteOnly", Json.bool(m, "inviteOnly", false), "expiration", Json.num(m, "expiration", -1),
                "guid", Json.str(m, "guid", ""), "uids", uids, "contents", contents,
                "passwordProtected", !Json.str(m, "passwordHash", "").isEmpty(), "groups", Json.strings(m, "groups"));
        if (!Json.str(m, "parent", "").isEmpty()) {
            out.put("parentMission", Json.str(m, "parent", ""));
        }
        if (o.changes()) {
            List<Map<String, Object>> ch = new ArrayList<>();
            for (Map<String, Object> c : Missions.list(m, "changes")) {
                Map<String, Object> res = Json.obj(c, "resource");
                boolean shown = res.isEmpty() || showsFile(viewer, m, resourceOf(Json.str(res, "uid", ""),
                        Json.str(res, "hash", "")));
                if (shown && inWindow(Json.str(c, "timestamp", ""), o.since(), o.until())) {
                    ch.add(changeJson(m, c));
                }
            }
            out.put("missionChanges", ch);
        }
        if (o.logs()) {
            List<Map<String, Object>> logs = new ArrayList<>();
            for (Map<String, Object> l : Missions.list(m, "logs")) {
                logs.add(logJson(m, l));
            }
            out.put("logs", logs);
        }
        return out;
    }

    private static Instant[] window(Request q) {
        Instant since = null;
        Instant until = null;
        long secago = MartiRoutes.parseLong(q.query("secago"), 0);
        if (secago > 0) {
            since = Instant.now().minusSeconds(secago);
        }
        if (q.query("start") != null) {
            since = CotEvent.time(q.query("start"));
        }
        if (q.query("end") != null) {
            until = CotEvent.time(q.query("end"));
        }
        return new Instant[] {since, until};
    }

    // Missions.

    private Response list(Request q) {
        Identity id = Api.who(q);
        boolean includePw = bool(q, "passwordProtected");
        String tool = q.query("tool", "");
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> m : ms().all()) {
            if (!visible(id, m) || sharedContainer(m) || (!Json.str(m, "passwordHash", "").isEmpty() && !includePw)) {
                continue;
            }
            if (!tool.isEmpty() && !first(Json.str(m, "tool", ""), "public").equalsIgnoreCase(tool)) {
                continue;
            }
            data.add(missionJson(Api.who(q), m, Opts.NONE));
        }
        return Response.apiResult("Mission", data);
    }

    private Response paged(Request q) {
        Identity id = Api.who(q);
        boolean includePw = !"false".equals(q.query("passwordProtected"));
        String tool = q.query("tool", "");
        String nameFilter = q.query("nameFilter", "").toLowerCase(Locale.ROOT);
        String uidFilter = q.query("uidFilter", "");
        List<String> keywords = q.query.getOrDefault("keywordFilter", List.of());
        List<String> groups = q.query.getOrDefault("groupFilter", List.of());
        List<Map<String, Object>> found = new ArrayList<>();
        for (Map<String, Object> m : ms().all()) {
            if (!visible(id, m) || sharedContainer(m) || (!Json.str(m, "passwordHash", "").isEmpty() && !includePw)) {
                continue;
            }
            if (!tool.isEmpty() && !first(Json.str(m, "tool", ""), "public").equalsIgnoreCase(tool)) {
                continue;
            }
            if (!nameFilter.isEmpty() && !name(m).toLowerCase(Locale.ROOT).contains(nameFilter)) {
                continue;
            }
            if (!uidFilter.isEmpty() && !uidFilter.equals(Json.str(m, "guid", ""))
                    && !uidFilter.equals(Json.str(m, "creatorUid", ""))) {
                continue;
            }
            if (!keywords.isEmpty() && keywords.stream().noneMatch(Json.strings(m, "keywords")::contains)) {
                continue;
            }
            if (!groups.isEmpty() && groups.stream().noneMatch(Json.strings(m, "groups")::contains)) {
                continue;
            }
            found.add(m);
        }
        String sort = q.query("sort", "");
        java.util.Comparator<Map<String, Object>> cmp = switch (sort) {
            case "createTime", "created" -> java.util.Comparator.comparing(m -> Json.str(m, "created", ""));
            case "creatorUid" -> java.util.Comparator.comparing(m -> Json.str(m, "creatorUid", ""));
            default -> java.util.Comparator.comparing(m -> name(m).toLowerCase(Locale.ROOT));
        };
        if ("false".equals(q.query("ascending"))) {
            cmp = cmp.reversed();
        }
        found.sort(cmp);
        int size = (int) MartiRoutes.parseLong(first(q.query("pagesize"), q.query("limit")), DEFAULT_PAGE_SIZE);
        size = Math.min(size <= 0 ? DEFAULT_PAGE_SIZE : size, MAX_PAGE_SIZE);
        int page = (int) Math.max(0, MartiRoutes.parseLong(q.query("page"), 0));
        int start = (int) Math.min((long) page * size, found.size());
        int end = Math.min(start + size, found.size());
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> m : found.subList(start, end)) {
            data.add(missionJson(Api.who(q), m, Opts.NONE));
        }
        return Response.json(Json.map("version", "3", "type", "Mission", "data", data,
                "nodeId", api.config().nodeId, "total", found.size()));
    }

    private boolean mayCreate(Identity id) {
        String re = policy().createGroupsRegex();
        if (re == null || re.isEmpty()) {
            return true;
        }
        try {
            Pattern p = Pattern.compile(re);
            for (String g : identityGroups(id)) {
                if (p.matcher(g).find()) {
                    return true;
                }
            }
        } catch (PatternSyntaxException e) {
            return false;
        }
        return false;
    }

    private Response create(Request q, String rawName) {
        Identity id = Api.who(q);
        String nm = rawName == null ? "" : rawName.strip();
        if (!validName(nm)) {
            return error(400, "invalid mission name");
        }
        String creator = first(q.query("creatorUid"), q.query("uid"), q.query("clientUid"));
        List<String> groups = new ArrayList<>(splitList(q.query("group")));
        groups.addAll(q.query.getOrDefault("groups", List.of()));
        if (groups.isEmpty()) {
            groups.addAll(identityGroups(id));
        }
        List<String> known = api.server.directory.groupNames();
        for (String g : groups) {
            if (!api.mayStoreIn(id, g)) {
                return error(403, "you are not a member of group " + g);
            }
            boolean member = id.allGroups().contains(g) || api.writeGroups(id).contains(g);
            if (!member && known.stream().noneMatch(g::equalsIgnoreCase)) {
                return error(404, "group not found: " + g);
            }
        }
        Map<String, Object> m;
        boolean isNew;
        synchronized (ms()) {
            m = ms().get(nm);
            isNew = m == null;
            if (isNew && !id.admin() && !mayCreate(id)) {
                return error(403, "you are not in a group allowed to create missions");
            }
            if (!isNew) {
                if (!visible(id, m)) {
                    return error(403, "only the mission owner can change this mission");
                }
                Map<String, Object> sub = ownSub(q, m, creator);
                String role = sub == null ? "" : Json.str(sub, "role", "");
                boolean creatorUser = !id.anonymous() && id.name().equals(Json.str(m, "creatorUser", ""));
                if (!id.admin() && !Missions.OWNER.equals(role) && !creatorUser) {
                    return error(403, "only the mission owner can change this mission");
                }
                if (policy().allowGroupChange() && (has(q, "group") || has(q, "groups"))) {
                    m.put("groups", groups);
                }
            } else {
                m = Json.map("name", nm, "guid", CotEvent.newUid(), "created", Instant.now().toString(),
                        "creatorUid", creator, "creatorUser", id.anonymous() ? "" : id.name(), "groups", groups,
                        "expiration", -1L, "keywords", new ArrayList<>(), "defaultRole", Missions.SUBSCRIBER,
                        "tool", "public");
            }
            for (String f : List.of("description", "chatRoom", "baseLayer", "bbox", "path", "classification", "tool")) {
                if (has(q, f)) {
                    m.put(f, q.query(f, ""));
                }
            }
            if (Json.str(m, "tool", "").isEmpty()) {
                m.put("tool", "public");
            }
            if (has(q, "defaultRole") && !Missions.normalizeRole(q.query("defaultRole")).isEmpty()) {
                m.put("defaultRole", Missions.normalizeRole(q.query("defaultRole")));
            }
            if (has(q, "inviteOnly")) {
                m.put("inviteOnly", bool(q, "inviteOnly"));
            }
            if (has(q, "expiration")) {
                try {
                    m.put("expiration", Long.parseLong(q.query("expiration").strip()));
                } catch (NumberFormatException e) {
                    return error(400, "expiration must be seconds since 1970 or -1");
                }
            }
            List<String> kws = q.query.get("keywords");
            if (kws != null && !kws.isEmpty()) {
                m.put("keywords", splitList(String.join(",", kws)));
            }
            String pw = q.query("password", "");
            if (isNew && !pw.isEmpty()) {
                m.put("passwordHash", Bcrypt.hash(pw));
            }
            if (isNew) {
                if (!creator.isEmpty()) {
                    Missions.list(m, "subs").add(Json.map("clientUid", creator, "username", id.name(),
                            "role", Missions.OWNER, "created", Instant.now().toString()));
                }
                Missions.addChange(m, Missions.change("CREATE_MISSION", creator, null));
            }
            m = ms().put(m);
        }
        Map<String, Object> out = missionJson(Api.who(q), m, Opts.NONE);
        if (!creator.isEmpty()) {
            out.put("token", ms().signToken(creator, id.name(), nm, Json.str(m, "guid", "")));
        }
        if (isNew) {
            out.put("ownerRole", Missions.roleJson(Missions.OWNER));
            LOG.info("mission created: " + name(m) + " by " + id.name());
            notifyAll(m, "t-x-m-n", "CREATE", creator);
            fed.created(m);
            return created(Response.apiResult("Mission", List.of(out)));
        }
        return Response.apiResult("Mission", List.of(out));
    }

    private Response dashList(Request q) {
        Identity id = Api.who(q);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> m : ms().all()) {
            if (!visible(id, m) || sharedContainer(m)) {
                continue;
            }
            Map<String, Object> j = missionJson(Api.who(q), m, Opts.NONE);
            j.put("subscribers", Missions.list(m, "subs").size());
            j.put("items", Missions.list(m, "items").size());
            j.put("files", Missions.list(m, "contents").size());
            j.put("changes", Missions.list(m, "changes").size());
            out.add(j);
        }
        return Response.json(out);
    }

    /** Creates a mission from a JSON body by passing its fields to the TAK create call as query parameters. */
    private Response dashCreate(Request q) throws IOException {
        Map<String, Object> b = Json.parseObject(q.bodyText());
        String nm = Json.str(b, "name", "").strip();
        if (ms().exists(nm)) {
            return Response.json(409, Json.map("error", "a mission with that name already exists"));
        }
        for (String f : List.of("description", "password", "defaultRole")) {
            if (!Json.str(b, f, "").isEmpty()) {
                q.query.put(f, List.of(Json.str(b, f, "")));
            }
        }
        if (b.containsKey("inviteOnly")) {
            q.query.put("inviteOnly", List.of(Boolean.toString(Json.bool(b, "inviteOnly", false))));
        }
        List<String> groups = Json.strings(b, "groups");
        if (!groups.isEmpty()) {
            q.query.put("groups", groups);
        }
        Response r = create(q, nm);
        if (r.status >= 300) {
            return r;
        }
        Map<String, Object> m = ms().get(nm);
        return Response.json(m == null ? Json.map("name", nm) : missionJson(Api.who(q), m, Opts.NONE));
    }

    private Response dashGet(Request q) {
        Map<String, Object> m = ms().get(q.param("name"));
        if (m == null || !visible(Api.who(q), m)) {
            return Response.json(404, Json.map("error", "mission not found"));
        }
        m = sharedContainer(m) ? visibleCopy(Api.who(q), m) : m;
        Map<String, Object> j = missionJson(Api.who(q), m, new Opts(true, true, null, null));
        List<Map<String, Object>> subs = new ArrayList<>();
        for (Map<String, Object> sub : Missions.list(m, "subs")) {
            if (!showsSubscription(q, m, sub)) {
                continue;
            }
            org.jtak.core.Client c = api.server.broker.byUid(Json.str(sub, "clientUid", ""));
            subs.add(Json.map("clientUid", Json.str(sub, "clientUid", ""), "callsign", c == null ? "" : c.callsign,
                    "username", Json.str(sub, "username", ""), "role", Json.str(sub, "role", ""),
                    "created", Json.str(sub, "created", "")));
        }
        j.put("subscriptions", subs);
        j.put("invitations", Missions.list(m, "invites"));
        return Response.json(j);
    }

    private Response dashDelete(Request q) {
        Identity id = Api.who(q);
        Map<String, Object> m = ms().get(q.param("name"));
        if (m == null || !visible(id, m)) {
            return Response.json(404, Json.map("error", "mission not found"));
        }
        if (!id.admin() && (id.anonymous() || !id.name().equals(Json.str(m, "creatorUser", "")))) {
            return Response.json(403, Json.map("error", "only the mission creator or an administrator can delete it"));
        }
        ms().delete(name(m));
        LOG.info("mission deleted: " + name(m) + " by " + id.name());
        notifyAll(m, "t-x-m-d", "DELETE", "");
        fed.deleted(m, "");
        return Response.json(Json.map("ok", true));
    }

    private Response get(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        String hash = Json.str(m, "passwordHash", "");
        if (!hash.isEmpty() && callerRole(q, m).isEmpty() && !Bcrypt.verify(q.query("password", ""), hash)) {
            return error(401, "this mission is password protected");
        }
        Instant[] w = window(q);
        return Response.apiResult("Mission", List.of(missionJson(Api.who(q), m,
                new Opts(bool(q, "changes"), bool(q, "logs"), w[0], w[1]))));
    }

    private Response delete(Request q, Target t) throws IOException {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_DELETE");
        if (policy().deleteRequiresOwner() && !Missions.OWNER.equals(callerRole(q, m))) {
            return error(403, "only the mission owner can delete this mission");
        }
        ms().delete(name(m));
        if (bool(q, "deepDelete")) {
            Identity id = Api.who(q);
            for (Map<String, Object> c : Missions.list(m, "contents")) {
                if (missionUsesHash(Json.str(c, "hash", ""))) {
                    continue;
                }
                Map<String, Object> res = api.server.files.get(Json.str(c, "uid", ""));
                if (res != null && Api.mayChangeFile(id, res)) {
                    api.server.files.delete(Json.str(res, "uid", ""));
                }
            }
        }
        LOG.info("mission deleted: " + name(m) + " by " + Api.who(q).name());
        notifyAll(m, "t-x-m-d", "DELETE", callerUid(q));
        fed.deleted(m, callerUid(q));
        return Response.apiResult("Mission", List.of(missionJson(Api.who(q), m, Opts.NONE)));
    }

    boolean missionUsesHash(String hash) {
        for (Map<String, Object> m : ms().all()) {
            if (Missions.find(Missions.list(m, "contents"), "hash", hash) != null) {
                return true;
            }
        }
        return false;
    }

    private Response deleteByQuery(Request q) throws IOException {
        String guid = q.query("guid", "");
        Map<String, Object> m = guid.isEmpty() ? null : ms().byGuid(guid);
        if (m == null) {
            m = ms().get(guid);
        }
        if (m == null) {
            return error(404, "mission not found");
        }
        return delete(q, new Target(name(m), null));
    }

    // Subscriptions and roles.

    // Creates or repairs the incident report container that every group shares, which never federates.
    private void ensureReportContainer() {
        synchronized (ms()) {
            Map<String, Object> m = ms().get(CiTrapRoutes.TOOL);
            if (m == null) {
                ms().put(Json.map("name", CiTrapRoutes.TOOL, "guid", CotEvent.newUid(), "description", "Reports",
                        "tool", CiTrapRoutes.TOOL, "created", Instant.now().toString(),
                        "defaultRole", Missions.SUBSCRIBER, "expiration", -1L, "keywords", new ArrayList<>(),
                        "groups", new ArrayList<>()));
            } else if (!CiTrapRoutes.TOOL.equals(Json.str(m, "tool", "")) || !Json.strings(m, "groups").isEmpty()) {
                ms().update(name(m), x -> {
                    x.put("tool", CiTrapRoutes.TOOL);
                    x.put("groups", new ArrayList<>());
                });
            }
        }
    }

    private Response subscribe(Request q, Target t) {
        Identity id = Api.who(q);
        Map<String, Object> m = load(q, t);
        String uid = first(q.query("uid"), q.query("clientUid"), callerUid(q));
        if (uid.isEmpty()) {
            return error(400, "uid is required");
        }
        Map<String, Object> tok = missionToken(q);
        boolean hasToken = tok != null && Json.str(tok, "MISSION_GUID", "").equals(Json.str(m, "guid", ""));
        boolean invited = isInvited(m, uid, id);
        if (!hasToken && ownSub(q, m, uid) == null && !id.admin()) {
            String hash = Json.str(m, "passwordHash", "");
            if (!hash.isEmpty() && !Bcrypt.verify(q.query("password", ""), hash)) {
                return error(401, "invalid mission password");
            }
            if (Json.bool(m, "inviteOnly", false) && !invited) {
                return error(403, "this mission is invite only");
            }
        }
        m = ms().update(name(m), x -> {
            if (callerSub(q, x, uid) == null) {
                String role = Missions.normalizeRole(Json.str(x, "defaultRole", ""));
                for (Map<String, Object> inv : Missions.list(x, "invites")) {
                    if (inviteMatches(inv, uid, id) && !Json.str(inv, "role", "").isEmpty()) {
                        role = Missions.normalizeRole(Json.str(inv, "role", ""));
                    }
                }
                List<Map<String, Object>> subs = Missions.list(x, "subs");
                Map<String, Object> waiting = unclaimedSub(x, uid);
                if (waiting != null) {
                    role = first(Missions.normalizeRole(Json.str(waiting, "role", "")), role);
                    subs.remove(waiting);
                }
                subs.add(Json.map("clientUid", uid, "username", id.name(), "role", role,
                        "created", Instant.now().toString()));
            }
            Missions.list(x, "invites").removeIf(inv -> inviteMatches(inv, uid, id));
        });
        Map<String, Object> sub = callerSub(q, m, uid);
        Instant[] w = window(q);
        Map<String, Object> data = Json.map("token", ms().signToken(uid, Json.str(sub, "username", ""), name(m),
                Json.str(m, "guid", "")),
                "clientUid", uid, "username", Json.str(sub, "username", ""),
                "createTime", Missions.isoOf(Json.str(sub, "created", "")),
                "role", Missions.roleJson(Json.str(sub, "role", "")),
                "mission", missionJson(Api.who(q), m, new Opts(w[0] != null, false, w[0], w[1])));
        LOG.info("mission subscription: " + name(m) + " client " + uid + " user " + id.name());
        return created(Response.apiResult("com.bbn.marti.sync.model.MissionSubscription", data));
    }

    private Response subscription(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        String uid = first(q.query("uid"), callerUid(q));
        Map<String, Object> sub = callerSub(q, m, uid);
        if (sub == null) {
            return error(404, "not subscribed");
        }
        String user = Json.str(sub, "username", "");
        return Response.apiResult("com.bbn.marti.sync.model.MissionSubscription", Json.map(
                "token", ms().signToken(uid, user, name(m), Json.str(m, "guid", "")), "clientUid", uid,
                "username", Json.str(sub, "username", ""), "createTime", Missions.isoOf(Json.str(sub, "created", "")),
                "role", Missions.roleJson(Json.str(sub, "role", ""))));
    }

    private Response unsubscribe(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        String uid = first(q.query("uid"), callerUid(q));
        Map<String, Object> sub = callerSub(q, m, uid);
        if (sub == null) {
            return error(404, "not subscribed");
        }
        String user = Json.str(sub, "username", "");
        if (!bool(q, "disconnectOnly")) {
            ms().update(name(m), x -> Missions.list(x, "subs").removeIf(s -> uid.equals(Json.str(s, "clientUid", ""))
                    && user.equalsIgnoreCase(Json.str(s, "username", ""))));
        }
        return Response.empty(200);
    }

    private Response subscriptions(Request q, Target t) {
        Set<String> uids = new LinkedHashSet<>();
        Map<String, Object> m = load(q, t);
        for (Map<String, Object> s : Missions.list(m, "subs")) {
            if (showsSubscription(q, m, s)) {
                uids.add(Json.str(s, "clientUid", ""));
            }
        }
        return Response.apiResult("MissionSubscription", List.copyOf(uids));
    }

    private static Map<String, Object> subJson(Map<String, Object> s) {
        return Json.map("clientUid", Json.str(s, "clientUid", ""), "username", Json.str(s, "username", ""),
                "createTime", Missions.isoOf(Json.str(s, "created", "")),
                "role", Missions.roleJson(Json.str(s, "role", "")));
    }

    private Response roles(Request q, Target t) {
        List<Map<String, Object>> data = new ArrayList<>();
        Map<String, Object> m = load(q, t);
        for (Map<String, Object> s : Missions.list(m, "subs")) {
            if (showsSubscription(q, m, s)) {
                data.add(subJson(s));
            }
        }
        return Response.apiResult("MissionSubscription", data);
    }

    private Response myRole(Request q, Target t) {
        String role = callerRole(q, load(q, t));
        return Response.apiResult("com.bbn.marti.sync.model.MissionRole",
                Missions.roleJson(role.isEmpty() ? Missions.READONLY : role));
    }

    private Response setRole(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_SET_ROLE");
        String target = q.query("clientUid", "");
        if (target.isEmpty()) {
            return error(400, "clientUid is required");
        }
        String raw = q.query("role", "");
        String role = Missions.normalizeRole(raw);
        if (!raw.isEmpty() && role.isEmpty()) {
            return error(400, "invalid role");
        }
        String deviceUser = deviceUser(target);
        m = ms().update(name(m), x -> {
            List<Map<String, Object>> subs = Missions.list(x, "subs");
            List<Map<String, Object>> invites = Missions.list(x, "invites");
            invites.removeIf(inv -> "clientuid".equalsIgnoreCase(Json.str(inv, "type", ""))
                    && target.equals(Json.str(inv, "invitee", "")));
            if (raw.isEmpty()) {
                subs.removeIf(s -> target.equals(Json.str(s, "clientUid", "")));
                return;
            }
            boolean found = false;
            for (Map<String, Object> s : subs) {
                if (target.equals(Json.str(s, "clientUid", ""))) {
                    s.put("role", role);
                    found = true;
                }
            }
            if (!found) {
                invites.add(Json.map("type", "clientUid", "invitee", target, "role", role, "username", deviceUser,
                        "creatorUid", callerUid(q), "created", Instant.now().toString()));
            }
        });
        CotEvent e = missionEvent(m, "t-x-m-r", "INVITE", callerUid(q));
        if (!raw.isEmpty()) {
            addRoleXml(e.detail.child("mission"), role);
        }
        sendToUid(target, e);
        return Response.empty(200);
    }

    private Response setSubscriptionRoles(Request q, Target t, String body) {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_SET_ROLE");
        if (!(Json.parse(body) instanceof List<?> raw)) {
            return error(400, "expected a JSON list of mission subscriptions");
        }
        List<String[]> changes = new ArrayList<>();
        for (Object o : raw) {
            if (!(o instanceof Map<?, ?> e)) {
                return error(400, "expected a JSON list of mission subscriptions");
            }
            Object r = e.get("role");
            String role = "";
            if (r instanceof Map<?, ?> rm) {
                role = String.valueOf(rm.get("type"));
            } else if (r != null) {
                role = r.toString();
            }
            role = Missions.normalizeRole(role);
            String uid = e.get("clientUid") == null ? "" : e.get("clientUid").toString();
            String user = e.get("username") == null ? "" : e.get("username").toString();
            if (role.isEmpty()) {
                return error(400, "invalid role for " + first(uid, user));
            }
            changes.add(new String[] {uid, user, role});
        }
        m = ms().update(name(m), x -> {
            for (String[] c : changes) {
                for (Map<String, Object> s : Missions.list(x, "subs")) {
                    boolean match = !c[0].isEmpty() ? c[0].equals(Json.str(s, "clientUid", ""))
                            : !c[1].isEmpty() && c[1].equalsIgnoreCase(Json.str(s, "username", ""));
                    if (match) {
                        s.put("role", c[2]);
                        c[0] = Json.str(s, "clientUid", "");
                    }
                }
            }
        });
        for (String[] c : changes) {
            CotEvent e = missionEvent(m, "t-x-m-r", "INVITE", first(q.query("creatorUid"), callerUid(q)));
            addRoleXml(e.detail.child("mission"), c[2]);
            sendToUid(c[0], e);
        }
        return Response.empty(200);
    }

    private static void addRoleXml(Xml mission, String role) {
        Xml rn = mission.add("role").attr("type", role);
        Xml perms = rn.add("permissions");
        for (String p : Missions.permissions(role)) {
            perms.add("permission").attr("type", p);
        }
    }

    private Response allSubscriptions(Request q) {
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> m : ms().all()) {
            if (!visible(Api.who(q), m)) {
                continue;
            }
            for (Map<String, Object> s : Missions.list(m, "subs")) {
                if (!showsSubscription(q, m, s)) {
                    continue;
                }
                Map<String, Object> j = subJson(s);
                j.put("missionName", name(m));
                j.put("missionGuid", Json.str(m, "guid", ""));
                data.add(j);
            }
        }
        return Response.apiResult("MissionSubscription", data);
    }

    private Response allSubscriptionsGuid(Request q) {
        if (!Api.who(q).admin()) {
            return error(403, "administrators only");
        }
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> m : ms().all()) {
            for (Map<String, Object> s : Missions.list(m, "subs")) {
                data.add(Json.map("missionName", name(m), "missionGuid", Json.str(m, "guid", ""),
                        "clientUid", Json.str(s, "clientUid", ""), "username", Json.str(s, "username", "")));
            }
        }
        return Response.apiResult("MissionSubscription", data);
    }

    private Response contacts(Request q, Target t) {
        List<Map<String, Object>> data = new ArrayList<>();
        Set<String> listed = new HashSet<>();
        Map<String, Object> m = load(q, t);
        for (Map<String, Object> s : Missions.list(m, "subs")) {
            String uid = Json.str(s, "clientUid", "");
            if (!showsSubscription(q, m, s) || !listed.add(uid)) {
                continue;
            }
            History.Entry stored = api.server.history.latest(uid);
            boolean seen = stored != null && Api.visible(Api.who(q), List.copyOf(stored.groups()), null);
            History.Entry dev = seen ? stored : null;
            CotEvent ev = dev == null ? null : dev.event();
            data.add(Json.map("uid", uid, "callsign", ev == null ? "" : ev.callsign(),
                    "username", Json.str(s, "username", ""), "team", ev == null ? "" : ev.groupName(),
                    "role", ev == null ? "" : ev.groupRole(),
                    "lastEventTime", dev == null ? "" : Missions.iso(dev.received()),
                    "lastStatus", connectionStatus(uid, stored != null && !seen)));
        }
        return Response.json(data);
    }

    // Whether a device is connected, left blank when the caller may not see that device's reports.
    private String connectionStatus(String uid, boolean hidden) {
        if (hidden) {
            return "";
        }
        return api.server.broker.byUid(uid) != null ? "Connected" : "Disconnected";
    }

    // Contents.

    private Response contentsList(Request q, Target t) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> c : Missions.list(load(q, t), "contents")) {
            out.add(contentJson(c));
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

    private static void fillItem(Map<String, Object> it, CotEvent e) {
        it.put("type", e.type);
        it.put("callsign", first(e.callsign(), Json.str(it, "callsign", "")));
        it.put("lat", e.lat);
        it.put("lon", e.lon);
        Xml icon = e.detail.child("usericon");
        if (icon != null) {
            it.put("iconsetPath", first(icon.attr("iconsetpath"), icon.attr("iconsetPath")));
        }
        Xml color = e.detail.child("color");
        if (color != null) {
            it.put("color", first(color.attr("argb"), color.attr("value")));
        }
    }

    private Response contentsAdd(Request q, Target t) throws IOException {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_WRITE");
        Map<String, Object> body;
        try {
            body = Json.parseObject(new String(q.body(4L << 20), java.nio.charset.StandardCharsets.UTF_8));
        } catch (Json.ParseException e) {
            return error(400, "expected JSON with hashes and/or uids");
        }
        List<String> hashes = Json.strings(body, "hashes");
        List<String> uids = Json.strings(body, "uids");
        Identity id = Api.who(q);
        for (String h : hashes) {
            if (api.visibleFile(id, h) == null) {
                return error(404, "no file with hash " + h);
            }
        }
        String creator = callerUid(q);
        List<Map<String, Object>> newRes = new ArrayList<>();
        List<Map<String, Object>> newItems = new ArrayList<>();
        m = ms().update(name(m), x -> {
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
                ms().setCot(name(m), Json.str(it, "uid", ""), c.event.toXmlString());
            }
        }
        for (Map<String, Object> res : newRes) {
            changed(m, "ADD_CONTENT", creator, res, null);
        }
        for (Map<String, Object> it : newItems) {
            changed(m, "ADD_CONTENT", creator, null, it);
        }
        return Response.apiResult("Mission", List.of(missionJson(Api.who(q), m, Opts.NONE)));
    }

    private Response contentsRemove(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_WRITE");
        Identity id = Api.who(q);
        String hash = q.query("hash", "");
        String uid = q.query("uid", "");
        String creator = callerUid(q);
        Map<String, Object>[] removed = newPair();
        try {
            m = ms().update(name(m), x -> {
                if (!hash.isEmpty()) {
                    List<Map<String, Object>> contents = Missions.list(x, "contents");
                    Map<String, Object> c = Missions.find(contents, "hash", hash.toLowerCase(Locale.ROOT));
                    if (c == null) {
                        c = Missions.find(contents, "uid", hash);
                    }
                    if (c == null) {
                        throw new MissionException(404, "content not found in mission");
                    }
                    checkSharedEntry(id, x, c, true);
                    contents.remove(c);
                    Map<String, Object> res = resourceOf(Json.str(c, "uid", ""), Json.str(c, "hash", ""));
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
                    checkSharedEntry(id, x, it, false);
                    Missions.list(x, "items").remove(it);
                    removed[1] = it;
                    Map<String, Object> ch = Missions.change("REMOVE_CONTENT", creator, uid);
                    ch.put("item", it);
                    Missions.addChange(x, ch);
                }
            });
        } catch (MissionException e) {
            return error(e.status, e.getMessage());
        }
        if (removed[1] != null) {
            ms().deleteCot(name(m), uid);
            changed(m, "REMOVE_CONTENT", creator, null, removed[1]);
        }
        if (removed[0] != null) {
            changed(m, "REMOVE_CONTENT", creator, removed[0], null);
        }
        return Response.apiResult("Mission", List.of(missionJson(Api.who(q), m, Opts.NONE)));
    }

    /** Adds or replaces a file in a mission by uid and tells subscribers. */
    Map<String, Object> putContent(String mission, Map<String, Object> res, String creator) {
        Map<String, Object> m = ms().update(mission, x -> {
            List<Map<String, Object>> contents = Missions.list(x, "contents");
            contents.removeIf(c -> Json.str(res, "uid", "").equals(Json.str(c, "uid", "")));
            contents.add(Json.map("uid", Json.str(res, "uid", ""), "hash", Json.str(res, "hash", ""),
                    "creatorUid", creator, "added", Instant.now().toString()));
            Map<String, Object> ch = Missions.change("ADD_CONTENT", creator, Json.str(res, "uid", ""));
            ch.put("resource", res);
            Missions.addChange(x, ch);
        });
        changed(m, "ADD_CONTENT", creator, res, null);
        return m;
    }

    /** Removes a file from a mission by uid, returning false when it was not there. */
    boolean dropContent(String mission, String uid, String creator) {
        Map<String, Object>[] removed = newPair();
        Map<String, Object> m = ms().update(mission, x -> {
            List<Map<String, Object>> contents = Missions.list(x, "contents");
            Map<String, Object> c = Missions.find(contents, "uid", uid);
            if (c != null) {
                contents.remove(c);
                Map<String, Object> res = resourceOf(uid, Json.str(c, "hash", ""));
                removed[0] = res;
                Map<String, Object> ch = Missions.change("REMOVE_CONTENT", creator, uid);
                ch.put("resource", res);
                Missions.addChange(x, ch);
            }
        });
        if (removed[0] != null) {
            changed(m, "REMOVE_CONTENT", creator, removed[0], null);
        }
        return removed[0] != null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object>[] newPair() {
        return (Map<String, Object>[]) new Map<?, ?>[2];
    }

    private Response contentsPackage(Request q, Target t) throws IOException {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_WRITE");
        Identity id = Api.who(q);
        String creator = callerUid(q);
        Map<String, Object> res = SyncRoutes.store(api.server.files, q, Json.map("name", name(m) + ".zip",
                "mimeType", "application/zip", "keywords", List.of("missionpackage"), "tool", "public",
                "submitter", id.name(), "creatorUid", creator, "groups", Json.strings(m, "groups"),
                "uid", CotEvent.newUid(), "package", true));
        m = ms().update(name(m), x -> {
            Missions.list(x, "contents").add(Json.map("uid", Json.str(res, "uid", ""), "hash", Json.str(res, "hash", ""),
                    "creatorUid", creator, "added", Instant.now().toString()));
            Map<String, Object> ch = Missions.change("ADD_CONTENT", creator, Json.str(res, "uid", ""));
            ch.put("resource", res);
            Missions.addChange(x, ch);
        });
        changed(m, "ADD_CONTENT", creator, res, null);
        return Response.apiResult("Mission", List.of(missionJson(Api.who(q), m, Opts.NONE)));
    }

    private Response itemKeywords(Request q, Target t, String kind, String key) throws IOException {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_WRITE");
        Identity id = Api.who(q);
        List<String> kws = new ArrayList<>();
        if (q.method.equals("PUT")) {
            kws = readKeywords(q);
            if (kws == null || kws.isEmpty()) {
                return error(400, "empty keywords array");
            }
        }
        List<String> set = kws;
        String creator = callerUid(q);
        try {
            m = ms().update(name(m), x -> {
                boolean found = false;
                List<Map<String, Object>> target = Missions.list(x, kind.equals("content") ? "contents" : "items");
                for (Map<String, Object> e : target) {
                    if (key.equals(Json.str(e, "uid", "")) || kind.equals("content") && key.equals(Json.str(e, "hash", ""))) {
                        checkSharedEntry(id, x, e, kind.equals("content"));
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
            return error(e.status, e.getMessage());
        }
        sendToSubscribers(m, missionEvent(m, "t-x-m-c", "CHANGE", creator), null);
        return Response.empty(200);
    }

    private static List<String> readKeywords(Request q) throws IOException {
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
        return uniqueSorted(out);
    }

    private Response changes(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        Instant[] w = window(q);
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> c : Missions.list(m, "changes")) {
            if (inWindow(Json.str(c, "timestamp", ""), w[0], w[1])) {
                list.add(c);
            }
        }
        if (bool(q, "squashed")) {
            Map<String, Integer> seen = new LinkedHashMap<>();
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> c : list) {
                String k = Json.str(c, "contentUid", "");
                if (k.isEmpty()) {
                    out.add(c);
                } else if (seen.containsKey(k)) {
                    out.set(seen.get(k), c);
                } else {
                    seen.put(k, out.size());
                    out.add(c);
                }
            }
            list = out;
        }
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> c : list) {
            data.add(changeJson(m, c));
        }
        return Response.apiResult("MissionChange", data);
    }

    private Response cot(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        Identity id = Api.who(q);
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><events>");
        for (Map<String, Object> it : Missions.list(m, "items")) {
            String uid = Json.str(it, "uid", "");
            String x = ms().cot(name(m), uid);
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

    private Response kml(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<kml xmlns=\"http://www.opengis.net/kml/2.2\"><Document><name>").append(Xml.escape(name(m)))
                .append("</name>");
        for (Map<String, Object> it : Missions.list(m, "items")) {
            b.append("<Placemark><name>").append(Xml.escape(first(Json.str(it, "callsign", ""), Json.str(it, "uid", ""))))
                    .append("</name><description>").append(Xml.escape(Json.str(it, "type", "")))
                    .append("</description><Point><coordinates>").append(Json.dbl(it, "lon", 0)).append(',')
                    .append(Json.dbl(it, "lat", 0)).append(",0</coordinates></Point></Placemark>");
        }
        b.append("</Document></kml>");
        return Response.bytes(200, "application/vnd.google-earth.kml+xml",
                b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).attachment(name(m) + ".kml");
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
            String n = hash.substring(0, 16) + "/" + first(SyncRoutes.safeName(Json.str(res, "name", "")), hash);
            entries.add(new Packages.Entry(n, java.nio.file.Files.readAllBytes(api.server.files.blob(hash))));
            names.add(n);
        }
        for (Map<String, Object> it : Missions.list(m, "items")) {
            String uid = Json.str(it, "uid", "");
            String x = ms().cot(name(m), uid);
            if (x != null) {
                String n = "cot/" + first(SyncRoutes.safeName(uid), "item") + ".cot";
                entries.add(new Packages.Entry(n, x.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                names.add(n);
            }
        }
        List<Packages.Entry> all = new ArrayList<>();
        all.add(new Packages.Entry("MANIFEST/manifest.xml", Packages.manifest(Json.str(m, "guid", ""), name(m), false,
                names).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        all.addAll(entries);
        return Packages.zip(all);
    }

    private Response archive(Request q, Target t) throws IOException {
        Map<String, Object> m = load(q, t);
        return Response.bytes(200, "application/zip", archiveBytes(m)).attachment(name(m) + ".zip");
    }

    // Logs.

    private Response logs(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> l : Missions.list(m, "logs")) {
            data.add(logJson(m, l));
        }
        return Response.apiResult("com.bbn.marti.sync.model.LogEntry", data);
    }

    private Response logCreate(Request q) throws IOException {
        Map<String, Object> body;
        try {
            body = Json.parseObject(new String(q.body(1 << 20), java.nio.charset.StandardCharsets.UTF_8));
        } catch (Json.ParseException e) {
            body = Map.of();
        }
        List<String> names = Json.strings(body, "missionNames");
        if (names.isEmpty()) {
            return error(400, "expected a log entry with missionNames");
        }
        Identity id = Api.who(q);
        String bodyId = Json.str(body, "id", "");
        String creator = Json.str(body, "creatorUid", "");
        Instant now = Instant.now();
        Instant dtg = Json.str(body, "dtg", "").isEmpty() ? now : CotEvent.time(Json.str(body, "dtg", ""));
        Map<String, Object> entry = Json.map("id", first(bodyId, CotEvent.newUid()), "content", Json.str(body, "content", ""),
                "creatorUid", creator, "servertime", now.toString(), "dtg", (dtg == null ? now : dtg).toString(),
                "created", now.toString(), "contentHashes", Json.strings(body, "contentHashes"),
                "keywords", Json.strings(body, "keywords"));
        boolean update = q.method.equals("PUT") && !bodyId.isEmpty();
        Map<String, Object> out = null;
        for (String n : names) {
            Map<String, Object> m = ms().get(n);
            if (m == null || !visible(id, m)) {
                return error(404, "mission not found: " + n);
            }
            if (!Missions.allows(callerRole(q, m), "MISSION_WRITE")) {
                return error(403, "your mission role does not allow MISSION_WRITE in " + n);
            }
            Map<String, Object> saved = new LinkedHashMap<>(entry);
            Map<String, Object> mm = ms().update(name(m), x -> {
                if (update) {
                    Map<String, Object> l = Missions.find(Missions.list(x, "logs"), "id", bodyId);
                    if (l != null) {
                        l.put("content", entry.get("content"));
                        l.put("keywords", entry.get("keywords"));
                        l.put("contentHashes", entry.get("contentHashes"));
                        saved.clear();
                        saved.putAll(l);
                    }
                } else {
                    Missions.list(x, "logs").add(entry);
                    Missions.addChange(x, Missions.change("CHANGE", creator, null));
                }
            });
            if (out == null) {
                out = logJson(mm, saved);
            }
            sendToSubscribers(mm, missionEvent(mm, "t-x-m-c-l", "CHANGE", creator), null);
            fed.log(mm, saved, false);
        }
        out.put("missionNames", names);
        Response r = Response.apiResult("com.bbn.marti.sync.model.LogEntry", out);
        return update ? r : created(r);
    }

    private Response logDelete(Request q, String logId) {
        boolean found = false;
        for (Map<String, Object> m : ms().all()) {
            if (!visible(Api.who(q), m) || Missions.find(Missions.list(m, "logs"), "id", logId) == null) {
                continue;
            }
            if (!Missions.allows(callerRole(q, m), "MISSION_WRITE")) {
                return error(403, "your mission role does not allow MISSION_WRITE");
            }
            Map<String, Object> gone = Missions.find(Missions.list(m, "logs"), "id", logId);
            ms().update(name(m), x -> Missions.list(x, "logs").removeIf(l -> logId.equals(Json.str(l, "id", ""))));
            fed.log(m, gone, true);
            found = true;
        }
        return found ? Response.empty(200) : error(404, "log entry not found");
    }

    private Response logGet(Request q, String logId) {
        for (Map<String, Object> m : ms().all()) {
            if (!visible(Api.who(q), m)) {
                continue;
            }
            Map<String, Object> l = Missions.find(Missions.list(m, "logs"), "id", logId);
            if (l != null) {
                return Response.apiResult("com.bbn.marti.sync.model.LogEntry", List.of(logJson(m, l)));
            }
        }
        return error(404, "log entry not found");
    }

    private Response allLogs(Request q) {
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> m : ms().all()) {
            if (visible(Api.who(q), m)) {
                for (Map<String, Object> l : Missions.list(m, "logs")) {
                    data.add(logJson(m, l));
                }
            }
        }
        return Response.apiResult("com.bbn.marti.sync.model.LogEntry", data);
    }

    // Mission settings.

    private Response keywords(Request q, Target t, String single) throws IOException {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_WRITE");
        List<String> kws = null;
        if (q.method.equals("PUT")) {
            kws = readKeywords(q);
            if (kws == null) {
                return error(400, "expected a JSON list of keywords");
            }
        }
        List<String> add = kws;
        String creator = callerUid(q);
        m = ms().update(name(m), x -> {
            List<String> cur = new ArrayList<>(Json.strings(x, "keywords"));
            if (add != null) {
                cur.addAll(add);
                x.put("keywords", uniqueSorted(cur));
            } else if (single != null) {
                cur.remove(single);
                x.put("keywords", cur);
            } else {
                x.put("keywords", new ArrayList<>());
            }
            Missions.addChange(x, Missions.change("CHANGE", creator, null));
        });
        sendToSubscribers(m, missionEvent(m, "t-x-m-c-k", "CHANGE", creator), null);
        return Response.apiResult("Mission", List.of(missionJson(Api.who(q), m, Opts.NONE)));
    }

    private Response password(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_SET_PASSWORD");
        String pw = q.query("password", "");
        if (q.method.equals("PUT") && pw.isEmpty()) {
            return error(400, "password is required");
        }
        boolean clear = q.method.equals("DELETE");
        ms().update(name(m), x -> x.put("passwordHash", clear ? "" : Bcrypt.hash(pw)));
        return Response.empty(200);
    }

    private Response expiration(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_SET_PASSWORD");
        long exp;
        try {
            exp = Long.parseLong(q.query("expiration", "").strip());
        } catch (NumberFormatException e) {
            return error(400, "expiration must be seconds since 1970 or -1");
        }
        fed.expiration(ms().update(name(m), x -> x.put("expiration", exp)));
        return Response.empty(200);
    }

    private Response setParent(Request q, Target t, String parentName) {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_WRITE");
        String parent = "";
        if (parentName != null && q.method.equals("PUT")) {
            Map<String, Object> p = ms().get(parentName);
            if (p == null) {
                return error(404, "parent mission not found");
            }
            if (name(p).equalsIgnoreCase(name(m))) {
                return error(400, "a mission cannot be its own parent");
            }
            for (String cur = name(p); !cur.isEmpty(); ) {
                Map<String, Object> up = ms().get(cur);
                if (up == null) {
                    break;
                }
                if (name(up).equalsIgnoreCase(name(m))) {
                    return error(400, "that would make a loop of parent missions");
                }
                cur = Json.str(up, "parent", "");
            }
            parent = name(p);
        }
        String set = parent;
        fed.parent(ms().update(name(m), x -> x.put("parent", set)));
        return Response.empty(200);
    }

    private Response parent(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        Map<String, Object> p = ms().get(Json.str(m, "parent", ""));
        if (p == null) {
            return error(404, "no parent mission");
        }
        return Response.apiResult("Mission", missionJson(Api.who(q), p, Opts.NONE));
    }

    private Response children(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> c : ms().all()) {
            if (Json.str(c, "parent", "").equalsIgnoreCase(name(m)) && visible(Api.who(q), c)) {
                data.add(missionJson(Api.who(q), c, Opts.NONE));
            }
        }
        return Response.apiResult("Mission", data);
    }

    private Response externalData(Request q, Target t, String idParam) throws IOException {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_WRITE");
        Map<String, Object> body = null;
        if (q.method.equals("POST") || q.method.equals("PUT")) {
            try {
                body = Json.parseObject(new String(q.body(1 << 20), java.nio.charset.StandardCharsets.UTF_8));
            } catch (Json.ParseException e) {
                return error(400, "expected JSON");
            }
            body.putIfAbsent("id", CotEvent.newUid());
        } else if (!q.method.equals("DELETE")) {
            return unknown();
        }
        Map<String, Object> data = body;
        String creator = callerUid(q);
        m = ms().update(name(m), x -> {
            List<Map<String, Object>> ext = Missions.list(x, "externalData");
            if (data == null) {
                ext.removeIf(d -> String.valueOf(d.get("id")).equals(idParam));
            } else {
                Map<String, Object> old = Missions.find(ext, "id", String.valueOf(data.get("id")));
                if (old != null) {
                    ext.set(ext.indexOf(old), data);
                } else {
                    ext.add(data);
                }
            }
            Missions.addChange(x, Missions.change("CHANGE", creator, null));
        });
        sendToSubscribers(m, missionEvent(m, "t-x-m-c-e", "CHANGE", creator), null);
        return Response.apiResult("Mission", List.of(missionJson(Api.who(q), m, Opts.NONE)));
    }

    private Response externalDataChanged(Request q, Target t, String extId) throws IOException {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_WRITE");
        if (Missions.find(Missions.list(m, "externalData"), "id", extId) == null) {
            return error(404, "external data not found");
        }
        String notes = first(q.query("notes"), q.bodyText().strip());
        String creator = first(q.query("creatorUid"), callerUid(q));
        m = ms().update(name(m), x -> Missions.addChange(x, Missions.change("CHANGE", creator, extId)));
        CotEvent e = missionEvent(m, "t-x-m-c-e", "CHANGE", creator);
        Xml ext = e.detail.child("mission").add("externalData").attr("uid", extId);
        if (!notes.isEmpty()) {
            ext.attr("notes", notes);
        }
        sendToSubscribers(m, e, null);
        return Response.empty(200);
    }

    private Response properties(Request q, Target t, String key) throws IOException {
        Map<String, Object> m = load(q, t);
        Map<String, Object> props = Json.obj(m, "properties");
        switch (q.method) {
            case "GET", "HEAD" -> {
                if (key != null) {
                    if (!props.containsKey(key)) {
                        return error(404, "no property with that key");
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
                require(q, m, "MISSION_WRITE");
                Map<String, Object> body;
                try {
                    body = Json.parseObject(new String(q.body(128 << 10), java.nio.charset.StandardCharsets.UTF_8));
                } catch (Json.ParseException e) {
                    body = Map.of();
                }
                String k = Json.str(body, "key", "");
                String v = Json.str(body, "value", "");
                if (k.isEmpty() || k.length() > MAX_NAME_CHARS || v.length() > 64 << 10) {
                    return error(400, "expected a key up to 255 characters and a value up to 64 KB");
                }
                String creator = first(q.query("creatorUid"), callerUid(q));
                try {
                    m = ms().update(name(m), x -> {
                        Map<String, Object> p = Missions.object(x, "properties");
                        if (!p.containsKey(k) && p.size() >= 1000) {
                            throw new MissionException(400, "a mission can have up to 1000 properties");
                        }
                        p.put(k, v);
                        Missions.addChange(x, Missions.change("CHANGE", creator, k));
                    });
                } catch (MissionException e) {
                    return error(e.status, e.getMessage());
                }
                sendToSubscribers(m, missionEvent(m, "t-x-m-c", "CHANGE", creator), null);
                return Response.apiResult("MissionProperty", Json.map("key", k, "value", v));
            }
            case "DELETE" -> {
                require(q, m, "MISSION_WRITE");
                String creator = first(q.query("creatorUid"), callerUid(q));
                ms().update(name(m), x -> {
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
                return unknown();
            }
        }
    }

    private Response token(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        String hash = Json.str(m, "passwordHash", "");
        if (!hash.isEmpty() && callerRole(q, m).isEmpty() && !Bcrypt.verify(q.query("password", ""), hash)) {
            return error(403, "wrong mission password");
        }
        return created(Response.apiResult("java.lang.String",
                ms().signToken(CotEvent.newUid(), "", name(m), Json.str(m, "guid", ""))));
    }

    // Invitations.

    // A subscription that an older server version gave a device before anyone subscribed it, or null.
    private static Map<String, Object> unclaimedSub(Map<String, Object> m, String uid) {
        for (Map<String, Object> s : Missions.list(m, "subs")) {
            if (uid.equals(Json.str(s, "clientUid", "")) && Json.str(s, "username", "").isEmpty()) {
                return s;
            }
        }
        return null;
    }

    // The signed-in user of the connected device with this uid, or an empty string when it is offline or anonymous.
    private String deviceUser(String uid) {
        org.jtak.core.Client c = api.server.broker.byUid(uid);
        return c == null || c.identity().anonymous() ? "" : c.identity().name();
    }

    // The subscription of the user streaming from this device, or null.
    private static Map<String, Object> senderSub(Map<String, Object> m, String uid, Identity sender) {
        for (Map<String, Object> s : Missions.list(m, "subs")) {
            if (uid.equals(Json.str(s, "clientUid", ""))
                    && sender.name().equalsIgnoreCase(Json.str(s, "username", ""))) {
                return s;
            }
        }
        return null;
    }

    private boolean inviteMatches(Map<String, Object> inv, String uid, Identity id) {
        String invitee = Json.str(inv, "invitee", "");
        switch (Json.str(inv, "type", "").toLowerCase(Locale.ROOT)) {
            case "clientuid" -> {
                String bound = Json.str(inv, "username", "");
                boolean user = bound.isEmpty() || id != null && !id.anonymous() && id.name().equalsIgnoreCase(bound);
                return invitee.equals(uid) && user;
            }
            case "callsign" -> {
                History.Entry d = api.server.history.latest(uid);
                return d != null && d.event().callsign().equalsIgnoreCase(invitee);
            }
            case "username" -> {
                return id != null && !id.anonymous() && id.name().equalsIgnoreCase(invitee);
            }
            case "group" -> {
                return id != null && (id.allGroups().contains(invitee) || identityGroups(id).contains(invitee));
            }
            case "team" -> {
                History.Entry d = api.server.history.latest(uid);
                return d != null && d.event().groupName().equalsIgnoreCase(invitee);
            }
            default -> {
                return false;
            }
        }
    }

    private boolean isInvited(Map<String, Object> m, String uid, Identity id) {
        for (Map<String, Object> inv : Missions.list(m, "invites")) {
            if (inviteMatches(inv, uid, id)) {
                return true;
            }
        }
        return false;
    }

    private Response invite(Request q, Target t, String type, String invitee) throws IOException {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_WRITE");
        String creator = callerUid(q);
        List<Map<String, Object>> invites = new ArrayList<>();
        if (type == null) {
            Object v;
            try {
                v = Json.parse(new String(q.body(1 << 20), java.nio.charset.StandardCharsets.UTF_8));
            } catch (Json.ParseException e) {
                v = null;
            }
            if (!(v instanceof List<?> l)) {
                return error(400, "expected a JSON list of invitations");
            }
            for (Object o : l) {
                if (o instanceof Map<?, ?> e) {
                    Object role = e.get("role");
                    String rt = role instanceof Map<?, ?> rm && rm.get("type") != null ? rm.get("type").toString() : "";
                    invites.add(Json.map("type", String.valueOf(e.get("type")), "invitee", String.valueOf(e.get("invitee")),
                            "role", rt.isEmpty() ? "" : Missions.normalizeRole(rt), "creatorUid", creator,
                            "created", Instant.now().toString()));
                }
            }
        } else {
            String rq = q.query("role", "");
            invites.add(Json.map("type", type, "invitee", invitee, "role", rq.isEmpty() ? "" : Missions.normalizeRole(rq),
                    "creatorUid", creator, "created", Instant.now().toString()));
        }
        for (Map<String, Object> inv : invites) {
            if (!INVITE_TYPES.contains(Json.str(inv, "type", "").toLowerCase(Locale.ROOT))) {
                return error(400, "invalid invitation type " + Json.str(inv, "type", ""));
            }
        }
        m = ms().update(name(m), x -> {
            List<Map<String, Object>> cur = Missions.list(x, "invites");
            for (Map<String, Object> inv : invites) {
                cur.removeIf(old -> Json.str(old, "type", "").equalsIgnoreCase(Json.str(inv, "type", ""))
                        && Json.str(old, "invitee", "").equals(Json.str(inv, "invitee", "")));
                cur.add(inv);
            }
        });
        for (Map<String, Object> inv : invites) {
            deliverInvite(m, inv);
        }
        return Response.empty(200);
    }

    private void deliverInvite(Map<String, Object> m, Map<String, Object> inv) {
        String role = first(Json.str(inv, "role", ""), Missions.normalizeRole(Json.str(m, "defaultRole", "")));
        String type = Json.str(inv, "type", "").toLowerCase(Locale.ROOT);
        String invitee = Json.str(inv, "invitee", "");
        for (Client c : api.server.broker.clients()) {
            String uid = c.uid;
            if (uid.isEmpty()) {
                continue;
            }
            boolean match = switch (type) {
                case "clientuid" -> uid.equals(invitee);
                case "callsign" -> c.callsign.equalsIgnoreCase(invitee);
                case "username" -> c.identity().name().equalsIgnoreCase(invitee);
                case "group" -> c.identity().allGroups().contains(invitee);
                case "team" -> c.team.equalsIgnoreCase(invitee);
                default -> false;
            };
            if (match) {
                CotEvent e = missionEvent(m, "t-x-m-i", "INVITE", Json.str(inv, "creatorUid", ""));
                Xml mn = e.detail.child("mission");
                mn.attr("token", ms().signToken(uid, "", name(m), Json.str(m, "guid", "")));
                addRoleXml(mn, role);
                c.send(Message.server(e));
            }
        }
    }

    private Response uninvite(Request q, Target t, String type, String invitee) {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_WRITE");
        ms().update(name(m), x -> Missions.list(x, "invites").removeIf(inv ->
                Json.str(inv, "type", "").equalsIgnoreCase(type) && Json.str(inv, "invitee", "").equals(invitee)));
        return Response.empty(200);
    }

    private Response invitations(Request q, Target only) {
        Identity id = Api.who(q);
        String uid = q.query("clientUid", "");
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> m : ms().all()) {
            if (only != null && only.name() != null && !name(m).equalsIgnoreCase(only.name())) {
                continue;
            }
            if (only != null && only.guid() != null && !only.guid().equals(Json.str(m, "guid", ""))) {
                continue;
            }
            if (!visible(id, m) && uid.isEmpty()) {
                continue;
            }
            for (Map<String, Object> inv : Missions.list(m, "invites")) {
                if (!uid.isEmpty() && !inviteMatches(inv, uid, id)) {
                    continue;
                }
                data.add(Json.map("missionName", name(m), "missionGuid", Json.str(m, "guid", ""),
                        "invitee", Json.str(inv, "invitee", ""), "type", Json.str(inv, "type", ""),
                        "role", Missions.roleJson(first(Json.str(inv, "role", ""), Json.str(m, "defaultRole", ""))),
                        "creatorUid", Json.str(inv, "creatorUid", ""),
                        "createTime", Missions.isoOf(Json.str(inv, "created", "")),
                        "token", ms().signToken(uid, "", name(m), Json.str(m, "guid", ""))));
            }
        }
        return Response.apiResult("MissionInvitation", data);
    }

    // Feeds, map layers and layer tree.

    private Response feedAdd(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_WRITE");
        String feedUid = q.query("dataFeedUid", "").strip();
        Map<String, Object> feedDef = feedUid.isEmpty() ? null : api.server.inputs.find(feedUid, true);
        if (feedDef == null || !feedUid.equals(Json.str(feedDef, "uuid", ""))) {
            return error(404, "no data feed with that dataFeedUid");
        }
        Identity caller = Api.who(q);
        List<String> feedGroups = Json.strings(feedDef, "filterGroups");
        if (!caller.admin() && !feedGroups.isEmpty() && feedGroups.stream().noneMatch(caller.allGroups()::contains)) {
            return error(403, "you cannot use that data feed");
        }
        Map<String, Object> mf = Json.map("uid", first(q.query("uid"), CotEvent.newUid()), "dataFeedUid", feedUid,
                "filterCallsign", q.query("filterCallsign", "").strip());
        String raw = q.query("filterCotTypes", "");
        if (!raw.isEmpty()) {
            List<String> types = new ArrayList<>();
            try {
                if (Json.parse(raw) instanceof List<?> l) {
                    for (Object o : l) {
                        types.add(String.valueOf(o));
                    }
                }
            } catch (Json.ParseException e) {
                types = splitList(raw);
            }
            mf.put("filterCotTypes", uniqueSorted(types));
        }
        List<String> pts = q.query.get("filterPolygon");
        if (pts != null && !pts.isEmpty()) {
            mf.put("filterPolygon", polygonParam(pts));
        }
        String creator = first(q.query("creatorUid"), callerUid(q));
        boolean[] added = {false};
        m = ms().update(name(m), x -> {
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
            notifyFeedChange(m, "CREATE_DATA_FEED", creator, mf);
            fed.feed(m, mf, "create");
        }
        return Response.apiResult("MissionFeed", feedJson(mf));
    }

    private Response feedDelete(Request q, Target t, String uid) {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_WRITE");
        String creator = first(q.query("creatorUid"), callerUid(q));
        Map<String, Object>[] removed = newPair();
        m = ms().update(name(m), x -> {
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
            return error(404, "that feed is not in the mission");
        }
        notifyFeedChange(m, "DELETE_DATA_FEED", creator, removed[0]);
        fed.feed(m, removed[0], "delete");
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

    void notifyFeedChange(Map<String, Object> m, String typ, String author, Map<String, Object> f) {
        CotEvent e = missionEvent(m, "t-x-m-c", "CHANGE", author);
        Xml mc = changeXml(m, typ, author, null, null);
        Xml mf = mc.add("missionFeed");
        mf.add("uid").text = Json.str(f, "uid", "");
        mf.add("dataFeedUid").text = Json.str(f, "dataFeedUid", "");
        if (!Json.str(f, "filterPolygon", "").isEmpty()) {
            mf.add("filterPolygon").text = Json.str(f, "filterPolygon", "");
        }
        mf.add("filterCotTypesSerialized").text = Json.write(Json.strings(f, "filterCotTypes"));
        if (!Json.str(f, "filterCallsign", "").isEmpty()) {
            mf.add("filterCallsign").text = Json.str(f, "filterCallsign", "");
        }
        e.detail.child("mission").add("MissionChanges").add(mc);
        sendToSubscribers(m, e, null);
    }

    static final List<String> LAYER_FIELDS = List.of("uid", "creatorUid", "name", "description", "type", "url",
            "tileType", "serverParts", "backgroundColor", "tileUpdate", "additionalParameters", "coordinateSystem",
            "version", "layers", "path", "after", "minZoom", "maxZoom", "north", "south", "east", "west", "opacity",
            "defaultLayer", "enabled", "ignoreErrors", "invertYCoordinate");

    private Response mapLayerSave(Request q, Target t) throws IOException {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_WRITE");
        Map<String, Object> raw;
        try {
            raw = Json.parseObject(new String(q.body(1 << 20), java.nio.charset.StandardCharsets.UTF_8));
        } catch (Json.ParseException e) {
            return error(400, "expected a MapLayer in JSON");
        }
        Map<String, Object> l = new LinkedHashMap<>();
        for (String f : LAYER_FIELDS) {
            if (raw.containsKey(f) && raw.get(f) != null) {
                l.put(f, raw.get(f));
            }
        }
        String nm = Json.str(l, "name", "").strip();
        if (nm.isEmpty() || nm.length() > MAX_NAME_CHARS || Json.str(l, "type", "").isEmpty()) {
            return error(400, "a map layer needs a name and a type");
        }
        String url = Json.str(l, "url", "");
        if (!url.isEmpty() && !url.matches("(?i)^(https?|file)://.*")) {
            return error(400, "a map layer url must start with http, https or file");
        }
        String creator = first(q.query("creatorUid"), callerUid(q));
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
        m = ms().update(name(m), x -> {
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
            return error(404, "no map layer with that uid in the mission");
        }
        notifyMapLayerChange(m, "ADD_CONTENT", creator, l);
        fed.mapLayer(m, l, creator, existed[0] ? "UPDATE_MAPLAYER" : "ADD_MAPLAYER_TO_MISSION");
        return Response.apiResult("MapLayer", l);
    }

    private Response mapLayerDelete(Request q, Target t, String uid) {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_WRITE");
        String creator = first(q.query("creatorUid"), callerUid(q));
        Map<String, Object>[] removed = newPair();
        m = ms().update(name(m), x -> {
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
            return error(404, "no map layer with that uid in the mission");
        }
        notifyMapLayerChange(m, "REMOVE_CONTENT", creator, removed[0]);
        fed.mapLayer(m, removed[0], creator, "REMOVE_MAPLAYER_FROM_MISSION");
        return Response.empty(200);
    }

    void notifyMapLayerChange(Map<String, Object> m, String typ, String author, Map<String, Object> l) {
        CotEvent e = missionEvent(m, "t-x-m-c", "CHANGE", author);
        Xml mc = changeXml(m, typ, author, null, null);
        Xml n = mc.add("mapLayer");
        for (String f : LAYER_FIELDS) {
            Object v = l.get(f);
            if (v != null && !String.valueOf(v).isEmpty()) {
                n.add(f).text = String.valueOf(v);
            }
        }
        e.detail.child("mission").add("MissionChanges").add(mc);
        sendToSubscribers(m, e, null);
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
        if (after != null && !after.isEmpty()) {
            for (int k = 0; k < list.size(); k++) {
                if (after.equals(Json.str(list.get(k), "uid", ""))) {
                    pos = k;
                }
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

    private Response layers(Request q, Target t, List<String> seg) {
        Map<String, Object> m = load(q, t);
        boolean read = q.method.equals("GET") || q.method.equals("HEAD");
        List<Map<String, Object>> all = Missions.list(m, "layers");
        if (read) {
            if (!seg.isEmpty()) {
                Map<String, Object> l = Missions.find(all, "uid", seg.get(0));
                return l == null ? error(404, "layer not found") : Response.apiResult("MissionLayer", layerJson(l, all));
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> l : all) {
                if (Json.str(l, "parent", "").isEmpty()) {
                    out.add(layerJson(l, all));
                }
            }
            return Response.apiResult("MissionLayer", out);
        }
        require(q, m, "MISSION_WRITE");
        String creator = callerUid(q);
        Map<String, Object>[] made = newPair();
        try {
            m = ms().update(name(m), x -> {
                List<Map<String, Object>> list = Missions.list(x, "layers");
                if (q.method.equals("PUT") && seg.isEmpty()) {
                    String typ = q.query("type", "").toUpperCase(Locale.ROOT);
                    String nm = q.query("name", "").strip();
                    if (nm.isEmpty() || !LAYER_TYPES.contains(typ)) {
                        throw new MissionException(400, "name and a type of GROUP, UID, CONTENTS, MAPLAYER or ITEM are required");
                    }
                    String uid = first(q.query("uid"), CotEvent.newUid());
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
            return error(e.status, e.getMessage());
        }
        sendToSubscribers(m, missionEvent(m, "t-x-m-c", "CHANGE", creator), null);
        if (made[0] != null) {
            return Response.apiResult("MissionLayer", layerJson(made[0], Missions.list(m, "layers")));
        }
        return Response.empty(200);
    }

    // Copy and send.

    private Response copy(Request q, Target t) {
        Map<String, Object> src = load(q, t);
        require(q, src, "MISSION_READ");
        String copyName = q.query("copyName", "").strip();
        if (!validName(copyName)) {
            return error(400, "copyName is required");
        }
        Identity id = Api.who(q);
        String creator = callerUid(q);
        Map<String, Object> m;
        synchronized (ms()) {
            if (ms().exists(copyName)) {
                return error(409, "a mission with that name already exists");
            }
            Map<String, Object> c = Json.parseObject(Json.write(src));
            c.put("name", copyName);
            c.put("guid", CotEvent.newUid());
            c.put("created", Instant.now().toString());
            c.put("creatorUid", creator);
            c.put("creatorUser", id.anonymous() ? "" : id.name());
            for (String k : List.of("parent", "subs", "invites", "logs", "changes", "properties", "passwordHash")) {
                c.remove(k);
            }
            c.put("nextSeq", 0L);
            if (has(q, "copyPath")) {
                c.put("path", q.query("copyPath", ""));
            }
            if (has(q, "defaultRole") && !Missions.normalizeRole(q.query("defaultRole")).isEmpty()) {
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
            m = ms().put(c);
        }
        for (Map<String, Object> it : Missions.list(src, "items")) {
            String x = ms().cot(name(src), Json.str(it, "uid", ""));
            if (x != null) {
                ms().setCot(name(m), Json.str(it, "uid", ""), x);
            }
        }
        LOG.info("mission copied from " + name(src) + " to " + name(m) + " by " + id.name());
        notifyAll(m, "t-x-m-n", "CREATE", creator);
        fed.created(m);
        Map<String, Object> out = missionJson(Api.who(q), m, Opts.NONE);
        if (!creator.isEmpty()) {
            out.put("token", ms().signToken(creator, id.name(), name(m), Json.str(m, "guid", "")));
            out.put("ownerRole", Missions.roleJson(Missions.OWNER));
        }
        return Response.apiResult("Mission", List.of(out));
    }

    private Response send(Request q, Target t) throws IOException {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_READ");
        List<String> contacts = new ArrayList<>();
        for (String c : q.query.getOrDefault("contacts", List.of())) {
            contacts.addAll(splitList(c));
        }
        if (contacts.isEmpty()) {
            return error(400, "empty contacts array");
        }
        Identity id = Api.who(q);
        byte[] data = archiveBytes(m);
        Files.Stored st = api.server.files.put(data);
        String fileName = first(SyncRoutes.safeName(name(m)), "mission") + ".zip";
        api.server.files.record(Json.map("uid", st.hash(), "hash", st.hash(), "name", fileName,
                "mimeType", "application/zip", "size", st.size(), "keywords", List.of("missionpackage"),
                "tool", "public", "creatorUid", callerUid(q), "submitter", id.name(),
                "groups", Json.strings(m, "groups"), "package", true));
        String url = api.baseUrl(q) + "/Marti/sync/content?hash=" + st.hash();
        CotEvent e = CotEvent.create(st.hash(), "b-f-t-r", CotEvent.FILE_SHARE_STALE_SECONDS);
        e.how = "h-e";
        e.hae = 0;
        e.detail.add("fileshare").attr("filename", fileName).attr("senderUrl", url)
                .attr("sizeInBytes", Long.toString(st.size())).attr("sha256", st.hash())
                .attr("senderUid", first(callerUid(q), "JTAK-Server")).attr("senderCallsign", first(id.name(), "JTAK Server"))
                .attr("name", name(m));
        e.detail.add("ackrequest").attr("uid", CotEvent.newUid()).attr("ackrequested", "true").attr("tag", fileName);
        for (String c : contacts) {
            Client target = api.server.broker.byUid(c);
            if (target != null) {
                target.send(Message.server(e));
            }
        }
        return Response.apiResult("Mission", List.of(missionJson(Api.who(q), m, Opts.NONE)));
    }

    // Notifications to clients.

    CotEvent missionEvent(Map<String, Object> m, String cotType, String msgType, String author) {
        CotEvent e = CotEvent.create(CotEvent.newUid(), cotType, CotEvent.CONTROL_STALE_SECONDS);
        e.how = "h-g-i-g-o";
        e.access = "Undefined";
        e.hae = 0;
        Xml mn = e.detail.add("mission").attr("type", msgType).attr("tool", first(Json.str(m, "tool", ""), "public"))
                .attr("name", name(m)).attr("guid", Json.str(m, "guid", ""));
        if (author != null && !author.isEmpty()) {
            mn.attr("authorUid", author);
        }
        return e;
    }

    private static Xml changeXml(Map<String, Object> m, String typ, String author, Map<String, Object> res,
                                 Map<String, Object> it) {
        Xml mc = new Xml("MissionChange");
        if (res != null) {
            Xml cr = mc.add("contentResource");
            cr.add("creatorUid").text = Json.str(res, "creatorUid", "");
            cr.add("expiration").text = Long.toString(Json.num(res, "expiration", -1));
            cr.add("groupVector").text = "0";
            cr.add("hash").text = Json.str(res, "hash", "");
            for (String k : Json.strings(res, "keywords")) {
                cr.add("keywords").text = k;
            }
            cr.add("mimeType").text = Json.str(res, "mimeType", "");
            cr.add("name").text = Json.str(res, "name", "");
            cr.add("size").text = Long.toString(Json.num(res, "size", 0));
            cr.add("submissionTime").text = Missions.isoOf(Json.str(res, "submitted", ""));
            cr.add("submitter").text = Json.str(res, "submitter", "");
            cr.add("tool").text = first(Json.str(res, "tool", ""), "public");
            cr.add("uid").text = Json.str(res, "uid", "");
            mc.add("contentUid").text = Json.str(res, "uid", "");
        }
        if (it != null) {
            Xml d = mc.add("details").attr("type", Json.str(it, "type", ""));
            for (String a : List.of("callsign", "color", "iconsetPath")) {
                if (!Json.str(it, a, "").isEmpty()) {
                    d.attr(a, Json.str(it, a, ""));
                }
            }
            d.add("location").attr("lat", Double.toString(Json.dbl(it, "lat", 0)))
                    .attr("lon", Double.toString(Json.dbl(it, "lon", 0)));
            mc.add("contentUid").text = Json.str(it, "uid", "");
        }
        mc.add("creatorUid").text = author == null ? "" : author;
        mc.add("isFederatedChange").text = "false";
        mc.add("missionGuid").text = Json.str(m, "guid", "");
        mc.add("missionName").text = name(m);
        mc.add("timestamp").text = CotEvent.fmtTime(Instant.now());
        mc.add("type").text = typ;
        return mc;
    }

    /** Tells subscribers and federates about a local content change. */
    private void changed(Map<String, Object> m, String typ, String author, Map<String, Object> res,
                         Map<String, Object> it) {
        notifyChange(m, typ, author, res, it);
        fed.changed(m, typ, author, res, it);
    }

    void notifyChange(Map<String, Object> m, String typ, String author, Map<String, Object> res,
                              Map<String, Object> it) {
        CotEvent e = missionEvent(m, "t-x-m-c", "CHANGE", author);
        e.detail.child("mission").add("MissionChanges").add(changeXml(m, typ, author, res, it));
        sendToSubscribers(m, e, null);
    }

    void notifyAll(Map<String, Object> m, String cotType, String msgType, String author) {
        CotEvent e = missionEvent(m, cotType, msgType, author);
        List<String> groups = Json.strings(m, "groups");
        Message msg = new Message(e, null, new LinkedHashSet<>(groups));
        msg.noCache = true;
        msg.everyone = groups.isEmpty();
        api.server.broker.route(msg);
    }

    private void sendToUid(String uid, CotEvent e) {
        Client c = api.server.broker.byUid(uid);
        if (c != null) {
            c.send(Message.server(e));
        }
    }

    void sendToSubscribers(Map<String, Object> m, CotEvent e, String exceptUid) {
        deliverToSubscribers(m, Message.server(e), exceptUid);
    }

    private void deliverToSubscribers(Map<String, Object> m, Message msg, String exceptUid) {
        Set<Client> sent = new HashSet<>();
        for (Map<String, Object> s : Missions.list(m, "subs")) {
            String uid = Json.str(s, "clientUid", "");
            if (uid.equals(exceptUid)) {
                continue;
            }
            Client c = api.server.broker.byUid(uid);
            if (c != null && c != msg.from && sent.add(c)) {
                c.send(msg);
            }
        }
    }

    /** A mission's link to a data feed with its filters ready to test. */
    private record FeedRef(String mission, List<String> types, String callsign, double[][] polygon) {
        boolean matches(CotEvent e) {
            if (!types.isEmpty() && types.stream().noneMatch(e.type::startsWith)) {
                return false;
            }
            if (!callsign.isEmpty() && !callsign.equalsIgnoreCase(e.callsign())) {
                return false;
            }
            return polygon == null || InputRoutes.inside(e.lat, e.lon, polygon);
        }
    }

    private volatile long feedIndexVersion = -1;
    private volatile Map<String, List<FeedRef>> feedIndex = Map.of();

    private Map<String, List<FeedRef>> feedIndex() {
        long v = ms().version();
        if (v != feedIndexVersion) {
            Map<String, List<FeedRef>> idx = new java.util.HashMap<>();
            for (Map<String, Object> m : ms().all()) {
                for (Map<String, Object> f : Missions.list(m, "feeds")) {
                    idx.computeIfAbsent(Json.str(f, "dataFeedUid", ""), k -> new ArrayList<>()).add(new FeedRef(name(m),
                            Json.strings(f, "filterCotTypes"), Json.str(f, "filterCallsign", ""),
                            InputRoutes.parsePolygon(Json.str(f, "filterPolygon", ""))));
                }
            }
            feedIndex = idx;
            feedIndexVersion = v;
        }
        return feedIndex;
    }

    /** Passes data feed CoT to the subscribers of missions that include the feed. */
    private void feedToMissions(Message msg) {
        Set<String> done = new HashSet<>();
        for (FeedRef r : feedIndex().getOrDefault(msg.feed, List.of())) {
            if (!done.contains(r.mission()) && r.matches(msg.event)) {
                Map<String, Object> m = ms().get(r.mission());
                if (m != null) {
                    done.add(r.mission());
                    deliverToSubscribers(m, msg, null);
                }
            }
        }
    }

    /** Stores CoT sent to a mission and passes it to the mission's subscribers. */
    private void onMessage(Message msg) {
        if (!msg.feed.isEmpty()) {
            feedToMissions(msg);
        }
        CotEvent e = msg.event;
        Set<String> names = new LinkedHashSet<>();
        for (CotEvent.Dest d : e.destinations()) {
            if (!d.mission.isEmpty()) {
                names.add(d.mission);
            } else if (!d.missionGuid.isEmpty()) {
                Map<String, Object> m = ms().byGuid(d.missionGuid);
                if (m != null) {
                    names.add(name(m));
                }
            }
        }
        if (names.isEmpty()) {
            return;
        }
        String sender = msg.from == null ? "" : msg.from.uid;
        for (String n : names) {
            Map<String, Object> m = ms().get(n);
            if (m == null) {
                continue;
            }
            if (msg.from != null) {
                Identity id = msg.from.identity();
                Map<String, Object> sub = senderSub(m, sender, id);
                String role = "";
                if (sub != null) {
                    role = Json.str(sub, "role", "");
                } else if (visible(id, m) && !Json.bool(m, "inviteOnly", false)
                        && Json.str(m, "passwordHash", "").isEmpty() && !policy().strictUidMembership()) {
                    role = Missions.normalizeRole(Json.str(m, "defaultRole", ""));
                }
                if (id.admin()) {
                    role = Missions.OWNER;
                }
                if (!Missions.allows(role, "MISSION_WRITE")) {
                    continue;
                }
            }
            boolean delete = e.type.equals("t-x-d-d");
            if (e.type.startsWith("b-t-f") || (e.type.startsWith("t-x") && !delete)) {
                deliverToSubscribers(m, msg, null);
                continue;
            }
            if (delete) {
                for (Xml link : e.detail.all("link")) {
                    String uid = link.attr("uid");
                    Map<String, Object>[] removed = newPair();
                    m = ms().update(name(m), x -> {
                        Map<String, Object> it = Missions.item(x, uid);
                        if (it != null) {
                            Missions.list(x, "items").remove(it);
                            removed[0] = it;
                            Map<String, Object> ch = Missions.change("REMOVE_CONTENT", sender, uid);
                            ch.put("item", it);
                            Missions.addChange(x, ch);
                        }
                    });
                    if (removed[0] != null) {
                        ms().deleteCot(name(m), uid);
                        changed(m, "REMOVE_CONTENT", sender, null, removed[0]);
                    }
                }
                deliverToSubscribers(m, msg, null);
                continue;
            }
            Map<String, Object>[] added = newPair();
            m = ms().update(name(m), x -> {
                Map<String, Object> it = Missions.item(x, e.uid);
                if (it != null) {
                    fillItem(it, e);
                    return;
                }
                Map<String, Object> nu = Json.map("uid", e.uid, "creatorUid", sender, "added", Instant.now().toString());
                fillItem(nu, e);
                Missions.list(x, "items").add(nu);
                added[0] = nu;
                Map<String, Object> ch = Missions.change("ADD_CONTENT", sender, e.uid);
                ch.put("item", nu);
                Missions.addChange(x, ch);
            });
            ms().setCot(name(m), e.uid, e.toXmlString());
            deliverToSubscribers(m, msg, null);
            if (added[0] != null) {
                changed(m, "ADD_CONTENT", sender, null, added[0]);
            }
        }
    }
}
