package org.jtak.api;

import org.jtak.Config;
import org.jtak.auth.Bcrypt;
import org.jtak.auth.Identity;
import org.jtak.core.Message;
import org.jtak.core.Missions;
import org.jtak.core.Missions.MissionException;
import org.jtak.cot.CotEvent;
import org.jtak.http.HttpException;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.util.Json;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static org.jtak.api.Api.USER;

/** The Marti mission API: data sync missions, subscriptions, roles, contents, logs, layers and invitations. */
final class MissionRoutes {
    private static final String MISSIONS_PATH = "/Marti/api/missions/";
    // Mission, keyword and layer names may be up to 255 characters, the limit TAK clients use.
    static final String PROTECTED = "this mission is protected; give its password or ask its owner for an invitation";
    private static final List<String> CONTENT_FIELDS = List.of("items", "contents", "feeds", "mapLayers", "externalData",
            "changes", "logs");
    /** The kinds of change that TAK clients can read. */
    private static final Set<String> CLIENT_CHANGES = Set.of("CREATE_MISSION", "DELETE_MISSION", "ADD_CONTENT", "REMOVE_CONTENT",
            "CREATE_DATA_FEED", "DELETE_DATA_FEED");
    static final int MAX_NAME_CHARS = 255;
    private static final int DEFAULT_PAGE_SIZE = 10;
    private static final int MAX_PAGE_SIZE = 500;
    static final Logger LOG = Logger.getLogger(MissionRoutes.class.getName());
    private final Api api;
    final MissionNotices notices;
    final MissionSubscriptions subscriptions;
    final MissionContents contents;
    final MissionLogs logs;
    final MissionInvites invites;
    final MissionLayers layers;
    private final MissionDashboard dashboard;
    final MissionSettings settings;
    private final ExCheckRoutes excheck;

    final MissionFederation fed;

    MissionRoutes(Api api) {
        this.api = api;
        this.notices = new MissionNotices(api, this);
        this.subscriptions = new MissionSubscriptions(api, this);
        this.contents = new MissionContents(api, this);
        this.logs = new MissionLogs(api, this);
        this.invites = new MissionInvites(api, this);
        this.layers = new MissionLayers(api, this);
        this.dashboard = new MissionDashboard(api, this);
        this.settings = new MissionSettings(api, this);
        this.excheck = new ExCheckRoutes(api, this);
        this.fed = new MissionFederation(api, this);
        api.server.federation.rol().app(fed);
        api.server.broker.addListener(notices::onMessage);
    }

    void register(Router r) {
        r.add("GET", "/Marti/api/missioncount", Api.USER, this::count);
        r.add("*", "/Marti/api/missions/{path*}", USER, this::dispatch);
        r.add("GET", "/Marti/api/pagedmissions", USER, this::paged);
        r.add("GET", "/api/missions", Api.SIGNED_IN, dashboard::dashList);
        r.add("POST", "/api/missions", Api.SIGNED_IN, dashboard::dashCreate);
        r.add("GET", "/api/missions/{name}", Api.SIGNED_IN, dashboard::dashGet);
        r.add("DELETE", "/api/missions/{name}", Api.SIGNED_IN, dashboard::dashDelete);
        excheck.register(r);
        new CiTrapRoutes(api, this).register(r);
    }

    Missions ms() {
        return api.server.missions;
    }

    /** The mission a request names, by name or by guid. */
    record Target(String name, String guid) {
    }

    // The folders after the missions address, decoded one by one so a name may hold an escaped slash.
    private static List<String> segments(Request q) {
        int end = q.target.indexOf('?');
        String raw = end < 0 ? q.target : q.target.substring(0, end);
        String decoded = q.param("path");
        if (!raw.startsWith(MISSIONS_PATH)) {
            return decoded.isEmpty() ? List.of() : Arrays.asList(decoded.split("/"));
        }
        String rest = raw.substring(MISSIONS_PATH.length());
        return rest.isEmpty() ? List.of() : Arrays.stream(rest.split("/")).map(Request::decodePath).toList();
    }

    private Response dispatch(Request q) throws Exception {
        List<String> seg = segments(q);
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
            return invites.invitations(q, null);
        }
        if (seg.size() == 3 && s0.equals("all") && seg.get(1).equals("subscriptions") && seg.get(2).equals("guid")) {
            return subscriptions.allSubscriptionsGuid(q);
        }
        if (seg.size() == 2 && s0.equals("all")) {
            return switch (seg.get(1)) {
                case "invitations" -> invites.invitations(q, null);
                case "subscriptions" -> subscriptions.allSubscriptions(q);
                case "logs" -> logs.allLogs(q);
                default -> unknown();
            };
        }
        if (seg.size() == 1 && s0.equalsIgnoreCase(ExCheckRoutes.TEMPLATES) && read) {
            excheck.ensureTemplates();
            return get(q, new Target(ExCheckRoutes.TEMPLATES, null));
        }
        if (seg.size() >= 2 && s0.equals("logs") && seg.get(1).equals("entries")) {
            if (seg.size() == 2 && write) {
                return logs.logCreate(q);
            }
            if (seg.size() == 3 && read) {
                return logs.logGet(q, seg.get(2));
            }
            if (seg.size() == 3 && method.equals("DELETE")) {
                return logs.logDelete(q, seg.get(2));
            }
            return unknown();
        }
        boolean byGuid = s0.equals("guid");
        if (byGuid && seg.size() < 2) {
            return unknown();
        }
        if (byGuid) {
            Map<String, Object> m = ms().byGuid(seg.get(1));
            Target t = new Target(m == null ? null : Json.str(m, "name", null), seg.get(1));
            return missionRoute(new MissionCall(q, t, seg.subList(2, seg.size())));
        }
        return missionRoute(new MissionCall(q, new Target(s0, null), seg.subList(1, seg.size())));
    }

    /** A request about one mission, with the parts of its path after the mission's name. */
    private record MissionCall(Request q, Target t, List<String> path) {
        boolean reads() {
            return q.method.equals("GET") || q.method.equals("HEAD");
        }

        boolean writes() {
            return q.method.equals("PUT") || q.method.equals("POST");
        }

        boolean deletes() {
            return q.method.equals("DELETE");
        }

        String action() {
            return path.isEmpty() ? "" : path.get(0);
        }

        /** The part after the action when it is the last one, or null. */
        String argument() {
            return path.size() == 2 ? path.get(1) : null;
        }
    }

    private Response missionRoute(MissionCall c) throws Exception {
        Request q = c.q();
        Target t = c.t();
        return switch (c.action()) {
            case "" -> wholeMission(c);
            case "subscription" -> subscriptionRoute(c);
            case "subscriptions" -> "roles".equals(c.argument()) ? subscriptions.roles(q, t) : subscriptions.subscriptions(q, t);
            case "role" -> q.method.equals("PUT") ? subscriptions.setRole(q, t) : subscriptions.myRole(q, t);
            case "contents" -> contentsRoute(c);
            case "changes" -> changes(q, t);
            case "cot" -> contents.cot(q, t);
            case "log" -> logs.logs(q, t);
            case "kml" -> contents.kml(q, t);
            case "archive" -> contents.archive(q, t);
            case "keywords" -> settings.keywords(q, t, c.argument());
            case "password" -> c.reads() ? unknown() : settings.password(q, t);
            case "expiration" -> c.reads() ? unknown() : settings.expiration(q, t);
            case "invite" -> c.reads() ? unknown() : inviteRoute(c);
            case "invitations" -> invites.invitations(q, t);
            case "contacts" -> subscriptions.contacts(q, t);
            case "parent" -> parentRoute(c);
            case "children" -> settings.children(q, t);
            case "externaldata" -> externalDataRoute(c);
            case "feed", "feeds" -> feedsRoute(c);
            case "maplayers" -> mapLayersRoute(c);
            case "properties" -> settings.properties(q, t, c.argument());
            case "layers" -> layers.layers(q, t, c.path().subList(1, c.path().size()));
            case "copy" -> c.writes() ? settings.copy(q, t) : unknown();
            case "send" -> c.writes() ? settings.send(q, t) : unknown();
            case "token" -> subscriptions.token(q, t);
            case "content", "uid" -> itemKeywordsRoute(c);
            default -> unknown();
        };
    }

    private Response wholeMission(MissionCall c) throws IOException {
        if (c.reads()) {
            return get(c.q(), c.t());
        }
        if (c.writes()) {
            return c.t().guid() != null ? unknown() : create(c.q(), c.t().name());
        }
        return c.deletes() ? delete(c.q(), c.t()) : unknown();
    }

    private Response subscriptionRoute(MissionCall c) throws IOException {
        if (c.q().method.equals("POST")) {
            String body = c.q().bodyText().strip();
            if (body.startsWith("[")) {
                return subscriptions.setSubscriptionRoles(c.q(), c.t(), body);
            }
        }
        if (c.writes()) {
            return subscriptions.subscribe(c.q(), c.t());
        }
        if (c.reads()) {
            return subscriptions.subscription(c.q(), c.t());
        }
        return c.deletes() ? subscriptions.unsubscribe(c.q(), c.t()) : unknown();
    }

    private Response contentsRoute(MissionCall c) throws IOException {
        if (c.writes()) {
            return "missionpackage".equals(c.argument()) ? contents.contentsPackage(c.q(), c.t())
                    : contents.contentsAdd(c.q(), c.t());
        }
        if (c.deletes()) {
            return contents.contentsRemove(c.q(), c.t());
        }
        return c.reads() ? contents.contentsList(c.q(), c.t()) : unknown();
    }

    private Response inviteRoute(MissionCall c) throws IOException {
        if (c.path().size() != 3) {
            return c.q().method.equals("POST") ? invites.invite(c.q(), c.t(), null, null) : unknown();
        }
        String type = c.path().get(1);
        String invitee = c.path().get(2);
        return c.deletes() ? invites.uninvite(c.q(), c.t(), type, invitee) : invites.invite(c.q(), c.t(), type, invitee);
    }

    private Response parentRoute(MissionCall c) {
        List<String> path = c.path();
        if (path.size() == 3 && path.get(1).equals("guid") && c.q().method.equals("PUT")) {
            Map<String, Object> p = ms().byGuid(path.get(2));
            return settings.setParent(c.q(), c.t(), p == null ? path.get(2) : Json.str(p, "name", ""));
        }
        if (!c.reads() && path.size() == 2 || c.deletes()) {
            return settings.setParent(c.q(), c.t(), c.argument());
        }
        return settings.parent(c.q(), c.t());
    }

    private Response externalDataRoute(MissionCall c) throws IOException {
        List<String> path = c.path();
        if (path.size() == 3 && path.get(2).equals("change") && c.q().method.equals("POST")) {
            return settings.externalDataChanged(c.q(), c.t(), path.get(1));
        }
        return path.size() > 2 ? unknown() : settings.externalData(c.q(), c.t(), c.argument());
    }

    private Response feedsRoute(MissionCall c) {
        if (c.argument() != null && c.deletes()) {
            return layers.feedDelete(c.q(), c.t(), c.argument());
        }
        if (c.path().size() != 1) {
            return unknown();
        }
        if (c.writes()) {
            return layers.feedAdd(c.q(), c.t());
        }
        if (!c.reads()) {
            return unknown();
        }
        List<Map<String, Object>> feeds = new ArrayList<>();
        for (Map<String, Object> feed : Missions.list(load(c.q(), c.t()), "feeds")) {
            feeds.add(layers.feedJson(feed));
        }
        return Response.apiResult("MissionFeed", feeds);
    }

    private Response mapLayersRoute(MissionCall c) throws IOException {
        if (c.argument() != null && c.deletes()) {
            return layers.mapLayerDelete(c.q(), c.t(), c.argument());
        }
        if (c.path().size() != 1) {
            return unknown();
        }
        if (c.writes()) {
            return layers.mapLayerSave(c.q(), c.t());
        }
        return c.reads() ? Response.apiResult("MapLayer", Missions.list(load(c.q(), c.t()), "mapLayers")) : unknown();
    }

    private Response itemKeywordsRoute(MissionCall c) throws IOException {
        boolean changes = c.q().method.equals("PUT") || c.deletes();
        boolean matches = c.path().size() == 3 && c.path().get(2).equals("keywords") && changes;
        return matches ? contents.itemKeywords(c.q(), c.t(), c.action(), c.path().get(1)) : unknown();
    }

    static Response unknown() {
        return Response.text(404, "not found");
    }

    static Response error(int status, String msg) {
        return Response.json(status, Json.map("error", msg));
    }

    static Response created(Response r) {
        r.status = 201;
        return r;
    }

    static boolean bool(Request q, String name) {
        return "true".equalsIgnoreCase(q.query(name, ""));
    }

    static boolean has(Request q, String name) {
        return q.query.containsKey(name);
    }

    static String first(String... v) {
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

    static List<String> uniqueSorted(List<String> in) {
        return new ArrayList<>(new java.util.TreeSet<>(in));
    }

    static boolean validName(String n) {
        return !n.isBlank()
                && n.length() <= MAX_NAME_CHARS
                && n.chars().noneMatch(c -> c == 0 || c == '\r' || c == '\n');
    }

    // Access rules.

    Map<String, Object> missionToken(Request q) {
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
                && Missions.opens(tok, m);
        return tokenFits || !id.anonymous() && !user.isEmpty() && id.name().equalsIgnoreCase(user);
    }

    // The caller's own subscription for this device, or null.
    Map<String, Object> ownSub(Request q, Map<String, Object> m, String uid) {
        for (Map<String, Object> s : Missions.list(m, "subs")) {
            if (uid.equals(Json.str(s, "clientUid", "")) && ownSubscription(q, m, s)) {
                return s;
            }
        }
        return null;
    }

    // The caller's subscription for this device, where anonymous callers share the one anonymous name.
    Map<String, Object> callerSub(Request q, Map<String, Object> m, String uid) {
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
    boolean showsSubscription(Request q, Map<String, Object> m, Map<String, Object> sub) {
        return !sharedContainer(m) || Api.who(q).admin() || ownSubscription(q, m, sub);
    }

    /** The caller's role in a mission, or an empty string when the caller has none. */
    String callerRole(Request q, Map<String, Object> m) {
        Identity id = Api.who(q);
        if (id.admin()) {
            return Missions.OWNER;
        }
        Map<String, Object> sub = ownSub(q, m, callerUid(q));
        if (sub != null) {
            return Missions.normalizeRole(Json.str(sub, "role", ""));
        }
        if (owns(id, m)) {
            return Missions.OWNER;
        }
        boolean mayEnter = !isProtected(m) || Missions.opens(missionToken(q), m);
        return mayEnter ? Missions.normalizeRole(Json.str(m, "defaultRole", "")) : "";
    }

    // True when this person made the mission or is an owner of it on any device.
    private static boolean owns(Identity id, Map<String, Object> m) {
        return !id.anonymous() && (id.name().equals(Json.str(m, "creatorUser", "")) || Missions.list(m, "subs").stream()
                .anyMatch(s -> id.name().equals(Json.str(s, "username", "")) && Missions.OWNER.equals(Json.str(s, "role", ""))));
    }

    /** The role in a mission of whoever sent this event, or an empty string when the sender has none. */
    String senderRole(Message msg, Map<String, Object> m) {
        Identity id = msg.sender();
        if (id == null) {
            return "";
        }
        if (id.admin() || msg.from == null && owns(id, m)) {
            return Missions.OWNER;
        }
        Map<String, Object> sub = senderSub(msg, id, m);
        if (sub != null) {
            return Missions.normalizeRole(Json.str(sub, "role", ""));
        }
        boolean mayEnter = visible(id, m) && !isProtected(m) && !policy().strictUidMembership();
        return mayEnter ? Missions.normalizeRole(Json.str(m, "defaultRole", "")) : "";
    }

    // The subscription of the sender's device, or of any of the person's devices when the event came through the web.
    private static Map<String, Object> senderSub(Message msg, Identity id, Map<String, Object> m) {
        if (msg.from == null && id.anonymous()) {
            return null;
        }
        return Missions.list(m, "subs").stream()
                .filter(s -> id.name().equalsIgnoreCase(Json.str(s, "username", "")))
                .filter(s -> msg.from == null || msg.from.uid.equals(Json.str(s, "clientUid", "")))
                .max(java.util.Comparator.comparing(s -> Missions.allows(Json.str(s, "role", ""), "MISSION_WRITE"))).orElse(null);
    }

    void require(Request q, Map<String, Object> m, String permission) {
        if (!Missions.allows(callerRole(q, m), permission)) {
            throw new HttpException(403, "your mission role does not allow " + permission);
        }
    }

    static boolean visible(Identity id, Map<String, Object> m) {
        return Api.visible(id, Json.strings(m, "groups"), Json.str(m, "creatorUser", ""));
    }

    /** The named mission when the caller may read it, or an error that says what is missing. */
    Map<String, Object> load(Request q, Target t) {
        Map<String, Object> m = loadListed(q, t);
        if (!mayRead(q, m)) {
            throw new HttpException(hasPassword(m) ? 401 : 403, PROTECTED);
        }
        return m;
    }

    static boolean hasPassword(Map<String, Object> m) {
        return !Json.str(m, "passwordHash", "").isEmpty();
    }

    private static boolean isProtected(Map<String, Object> m) {
        return hasPassword(m) || Json.bool(m, "inviteOnly", false);
    }

    boolean hasTokenFor(Request q, Map<String, Object> m) {
        Map<String, Object> token = missionToken(q);
        return Missions.opens(token, m);
    }

    /** True when the caller belongs to the mission, was invited to it or sent its password. */
    boolean hasJoined(Request q, Map<String, Object> m) {
        return Api.who(q).admin() || hasTokenFor(q, m) || !callerRole(q, m).isEmpty()
                || Missions.list(m, "subs").stream().anyMatch(sub -> ownSubscription(q, m, sub));
    }

    /** True when the caller may read what is inside a mission its groups can see. */
    boolean mayRead(Request q, Map<String, Object> m) {
        return !isProtected(m) || hasJoined(q, m) || refusal(q, m, callerUid(q)) == null;
    }

    /** Why a newcomer may not enter a protected mission, or null when the password and invitation are in order. */
    Response refusal(Request q, Map<String, Object> m, String uid) {
        String password = q.query("password", "");
        boolean opens = hasPassword(m) && !password.isEmpty() && Bcrypt.verify(password, Json.str(m, "passwordHash", ""));
        if (hasPassword(m) && !opens) {
            return error(401, "invalid mission password");
        }
        if (Json.bool(m, "inviteOnly", false) && !invites.isInvited(m, uid, Api.who(q))) {
            return error(403, "this mission is invite only");
        }
        return null;
    }

    /** The mission as a list shows it, without its content when the caller may not read it. */
    Map<String, Object> listedJson(Request q, Map<String, Object> m) {
        if (mayRead(q, m)) {
            return missionJson(Api.who(q), m, Opts.NONE);
        }
        Map<String, Object> outline = new LinkedHashMap<>(m);
        CONTENT_FIELDS.forEach(outline::remove);
        return missionJson(Api.who(q), outline, Opts.NONE);
    }

    /** The mission a request names, or null when there is none, where a guid also works in place of the name. */
    Map<String, Object> find(Target t) {
        if (t.guid() != null) {
            return ms().byGuid(t.guid());
        }
        Map<String, Object> named = ms().get(t.name());
        return named != null ? named : ms().byGuid(t.name());
    }

    /** The named mission when the caller's groups can see that it exists. */
    Map<String, Object> loadListed(Request q, Target t) {
        if (t.guid() == null && CiTrapRoutes.TOOL.equalsIgnoreCase(t.name())) {
            ensureReportContainer();
        }
        Map<String, Object> m = find(t);
        if (m == null) {
            throw new HttpException(404, "mission not found");
        }
        if (!visible(Api.who(q), m)) {
            throw new HttpException(403, "you are not in a group that can see this mission");
        }
        return sharedContainer(m) ? visibleCopy(Api.who(q), m) : m;
    }

    // A copy of a shared container mission holding only the files, and changes to files, the viewer may see.
    Map<String, Object> visibleCopy(Identity viewer, Map<String, Object> m) {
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

    Config.MissionPolicy policy() {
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

    static Map<String, Object> linkJson(Map<String, Object> link) {
        return Json.map("name", Json.str(link, "name", ""), "tool", Json.str(link, "tool", ""), "urlData", Json.str(link, "urlData", ""),
                "notes", Json.str(link, "notes", ""), "uid", Missions.linkUid(link), "urlView", Json.str(link, "urlView", ""));
    }

    Map<String, Object> resourceOf(String uid, String hash) {
        Map<String, Object> res = api.server.files.get(uid);
        if (res == null) {
            res = api.server.files.get(hash);
        }
        return res != null ? res : Json.map("uid", uid, "hash", hash);
    }

    Map<String, Object> contentJson(Map<String, Object> c) {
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
                "missionName", name(m), "missionGuid", Json.str(m, "guid", ""), "timestamp", Missions.isoOf(Json.str(c, "timestamp", "")),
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
            out.put("missionFeed", layers.feedJson(feed));
        }
        Map<String, Object> layer = Json.obj(c, "mapLayer");
        if (!layer.isEmpty()) {
            out.put("mapLayer", layer);
        }
        Map<String, Object> link = Json.obj(c, "externalData");
        if (!link.isEmpty()) {
            out.put("externalData", linkJson(link));
        }
        String mapItem = Json.str(c, "contentUid", "");
        if (!mapItem.isEmpty() && res.isEmpty() && feed.isEmpty() && layer.isEmpty()) {
            out.put("contentUid", mapItem);
        }
        return out;
    }

    /** Which parts of a mission to include in its JSON. */
    record Opts(boolean changes, boolean logs, Instant since, Instant until) {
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
    void checkSharedEntry(Identity id, Map<String, Object> m, Map<String, Object> entry, boolean file) {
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
        return !sharedContainer(m) || viewer.admin() || contents.latestVisible(uid, viewer) != null;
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
            feeds.add(layers.feedJson(f));
        }
        Map<String, Object> out = Json.map("name", name(m), "description", Json.str(m, "description", ""),
                "chatRoom", Json.str(m, "chatRoom", ""), "baseLayer", Json.str(m, "baseLayer", ""),
                "bbox", Json.str(m, "bbox", ""), "path", Json.str(m, "path", ""),
                "classification", Json.str(m, "classification", ""), "tool", first(Json.str(m, "tool", ""), "public"),
                "keywords", Json.strings(m, "keywords"), "creatorUid", Json.str(m, "creatorUid", ""),
                "createTime", Missions.isoOf(Json.str(m, "created", "")),
                "externalData", Missions.list(m, "externalData").stream().map(MissionRoutes::linkJson).toList(),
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
                if (shown && isListed(c, o.since(), o.until())) {
                    ch.add(changeJson(m, c));
                }
            }
            out.put("missionChanges", ch);
        }
        if (o.logs()) {
            List<Map<String, Object>> logs = new ArrayList<>();
            for (Map<String, Object> l : Missions.list(m, "logs")) {
                logs.add(MissionLogs.logJson(m, l));
            }
            out.put("logs", logs);
        }
        return out;
    }

    static Instant[] window(Request q) {
        Instant since = null;
        Instant until = null;
        long secago = MartiRoutes.parseLong(q.query("secago"), 0);
        if (secago > 0) {
            since = org.jtak.util.Times.secondsBefore(Instant.now(), secago);
        }
        since = Api.requestTime(q.query("start"), since);
        until = Api.requestTime(q.query("end"), until);
        return new Instant[] {since, until};
    }

    // Missions.

    // True when the caller may see the mission and it belongs to the tool the request names.
    private static boolean isListed(Request q, Map<String, Object> m, boolean includePassword) {
        String tool = q.query("tool", "");
        return visible(Api.who(q), m) && !sharedContainer(m) && (includePassword || !hasPassword(m))
                && (tool.isEmpty() || first(Json.str(m, "tool", ""), "public").equalsIgnoreCase(tool));
    }

    /** How many missions the caller may see. */
    Response count(Request q) {
        boolean includePw = !"false".equals(q.query("passwordProtected"));
        return Response.apiResult("java.lang.Integer", ms().all().stream().filter(m -> isListed(q, m, includePw)).count());
    }

    private Response list(Request q) {
        boolean includePw = bool(q, "passwordProtected");
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> m : ms().all()) {
            if (!isListed(q, m, includePw)) {
                continue;
            }
            data.add(listedJson(q, m));
        }
        return Response.apiResult("Mission", data);
    }

    private Response paged(Request q) {
        Identity id = Api.who(q);
        boolean includePw = !"false".equals(q.query("passwordProtected"));
        String nameFilter = q.query("nameFilter", "").toLowerCase(Locale.ROOT);
        String uidFilter = q.query("uidFilter", "");
        List<String> keywords = q.query.getOrDefault("keywordFilter", List.of());
        List<String> groups = q.query.getOrDefault("groupFilter", List.of());
        List<Map<String, Object>> found = new ArrayList<>();
        for (Map<String, Object> m : ms().all()) {
            if (!isListed(q, m, includePw)) {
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
        long asked = MartiRoutes.parseLong(first(q.query("pagesize"), q.query("limit")), DEFAULT_PAGE_SIZE);
        int size = asked <= 0 ? DEFAULT_PAGE_SIZE : (int) Math.min(asked, MAX_PAGE_SIZE);
        long page = Math.clamp(MartiRoutes.parseLong(q.query("page"), 0), 0, found.size());
        int start = (int) Math.min(page * size, found.size());
        int end = Math.min(start + size, found.size());
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> m : found.subList(start, end)) {
            data.add(listedJson(q, m));
        }
        return Response.json(Json.map("version", "3", "type", "Mission", "data", data,
                "nodeId", api.config().nodeId, "total", found.size()));
    }

    /** True when the server's group rule lets this identity create missions. */
    boolean mayCreate(Identity id) {
        if (id.admin()) {
            return true;
        }
        String re = policy().createGroupsRegex();
        if (re.isEmpty()) {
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

    Response create(Request q, String rawName) {
        Identity id = Api.who(q);
        String nm = rawName.strip();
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
            if (!api.isIn(id, g) && known.stream().noneMatch(g::equalsIgnoreCase)) {
                return error(404, "group not found: " + g);
            }
        }
        Map<String, Object> m;
        boolean isNew;
        synchronized (ms()) {
            m = ms().get(nm);
            isNew = m == null;
            if (isNew && !mayCreate(id)) {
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
            if (has(q, "keywords")) {
                m.put("keywords", splitList(String.join(",", q.query.get("keywords"))));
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
            out.put("token", ms().signToken(creator, id.name(), m));
        }
        if (isNew) {
            out.put("ownerRole", Missions.roleJson(Missions.OWNER));
            LOG.info("mission created: " + name(m) + " by " + id.name());
            notices.notifyAll(m, "t-x-m-n", "CREATE", creator);
            fed.created(m);
            return created(Response.apiResult("Mission", List.of(out)));
        }
        return Response.apiResult("Mission", List.of(out));
    }

    private Response get(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        Instant[] w = window(q);
        return Response.apiResult("Mission", List.of(missionJson(Api.who(q), m,
                new Opts(bool(q, "changes"), bool(q, "logs"), w[0], w[1]))));
    }

    private Response delete(Request q, Target t) throws IOException {
        Map<String, Object> m = load(q, t);
        require(q, m, "MISSION_DELETE");
        ms().delete(name(m));
        LOG.info("mission deleted: " + name(m) + " by " + Api.who(q).name());
        notices.notifyAll(m, "t-x-m-d", "DELETE", callerUid(q));
        fed.deleted(m, callerUid(q));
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
        return Response.apiResult("Mission", List.of(missionJson(Api.who(q), m, Opts.NONE)));
    }

    boolean missionUsesHash(String hash) {
        return ms().listsContent(hash);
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

    @SuppressWarnings("unchecked")
    static Map<String, Object>[] newPair() {
        return (Map<String, Object>[]) new Map<?, ?>[2];
    }

    /** The newest change first, with only the latest one of each item unless every step is asked for. */
    private Response changes(Request q, Target t) {
        Map<String, Object> m = load(q, t);
        Instant[] w = window(q);
        boolean showsEveryStep = "false".equalsIgnoreCase(q.query("squashed", ""));
        Set<String> seen = new HashSet<>();
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> c : Missions.list(m, "changes").reversed()) {
            if (!isListed(c, w[0], w[1])) {
                continue;
            }
            String content = Json.str(c, "contentUid", "");
            if (showsEveryStep || content.isEmpty() || seen.add(content)) {
                data.add(changeJson(m, c));
            }
        }
        return Response.apiResult("MissionChange", data);
    }

    private static boolean isListed(Map<String, Object> change, Instant since, Instant until) {
        return CLIENT_CHANGES.contains(Json.str(change, "type", "")) && inWindow(Json.str(change, "timestamp", ""), since, until);
    }
}
