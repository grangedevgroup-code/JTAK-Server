package org.jtak.api;

import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.http.HttpException;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.History;
import org.jtak.util.Json;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.PUBLIC;
import static org.jtak.api.Api.SIGNED_IN;
import static org.jtak.api.Api.USER;

/** The core Marti API that TAK clients call: version, contacts, groups and CoT lookups. */
final class MartiRoutes {
    private static final int MAX_EVENTS_PER_UID = 10_000;

    private final Api api;

    MartiRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("GET", "/Marti/api/version", PUBLIC, q -> Response.ok("JTAK Server " + api.server.version));
        r.add("GET", "/Marti/api/version/config", PUBLIC, this::versionConfig);
        r.add("GET", "/Marti/api/version/info", PUBLIC, q -> Response.json(versionInfo(api.server.version)));
        r.add("GET", "/Marti/api/node/id", PUBLIC, q -> Response.ok(api.config().nodeId));
        r.add("GET", "/Marti/api/util/isSecure", PUBLIC, q -> Response.json(q.secure));
        r.add("GET", "/Marti/api/util/user/roles", USER, this::roles);
        r.add("GET", "/Marti/api/util/isAdmin", USER, q -> Response.json(Api.who(q).admin()));
        r.add("GET", "/Marti/api/clientEndPoints", USER, this::clientEndpoints);
        r.add("GET", "/Marti/api/contacts/all", USER, this::contacts);
        r.add("GET", "/Marti/api/contacts/all/full", USER, this::contacts);
        r.add("GET", "/Marti/api/contacts/all/lite", USER, this::contacts);
        r.add("GET", "/Marti/api/groups/all", USER, this::groups);
        r.add("GET", "/Marti/api/groups/user", USER, this::groups);
        r.add("GET", "/Marti/api/groups", USER, this::groups);
        r.add("GET", "/Marti/api/groups/groupCacheEnabled", USER,
                q -> Response.apiResult("java.lang.Boolean", false));
        r.add("GET", "/Marti/api/groups/members", USER, this::groupMembers);
        r.add("GET", "/Marti/api/groups/{name}/{direction}", USER, this::group);
        r.add("GET", "/Marti/api/users/all", SIGNED_IN, this::usersAll);
        r.add("GET", "/Marti/api/users/{connectionId}", ADMIN, this::userByConnection);
        r.add("GET", "/Marti/api/home", USER, q -> Response.apiResult("String", "home"));
        r.add("GET", "/Marti/api/cot/xml/{uid}", USER, this::cotXml);
        r.add("GET", "/Marti/api/cot/xml/{uid}/all", USER, this::cotXmlAll);
        r.add("GET", "/Marti/api/cot/sa", USER, this::cotSa);
        r.add("GET", "/Marti/api/cot/matchUid", USER, this::matchUid);
        r.add("GET", "/Marti/api/uidsearch", USER, this::uidSearch);
        r.add("POST", "/Marti/api/cot", USER, this::postCot);
        r.add("GET", "/Marti/api/repeater/list", USER, this::repeaterList);
        r.add("DELETE", "/Marti/api/repeater/remove/{uid}", ADMIN, q -> api.server.broker.cancelRepeat(q.param("uid"))
                ? Response.empty(200) : Response.text(404, "not repeating"));
        r.add("GET", "/Marti/api/repeater/period", USER,
                q -> Response.apiResult("java.lang.Integer", api.server.broker.repeaterSeconds()));
        r.add("POST", "/Marti/api/repeater/period", ADMIN, q -> {
            int s = (int) parseLong(q.bodyText().strip(), -1);
            if (s < 1 || s > 3600) {
                return Response.text(400, "the period is 1 to 3600 seconds");
            }
            api.server.broker.setRepeaterSeconds(s);
            org.jtak.Config c = org.jtak.Config.load(api.server.dataDir.resolve("config.json"));
            c.repeaterSeconds = s;
            api.server.updateConfig(c);
            return Response.apiResult("java.lang.Integer", s);
        });
    }

    // The version split into major, minor and patch numbers, with the branch and variant names.
    static Map<String, Object> versionInfo(String version) {
        String[] parts = version.split("[.-]");
        long[] numbers = new long[3];
        for (int k = 0; k < numbers.length && k < parts.length; k++) {
            numbers[k] = versionNumber(parts[k]);
        }
        return Json.map("major", numbers[0], "minor", numbers[1], "patch", numbers[2], "branch", "JTAK Server",
                "variant", "DIRECT");
    }

    // One part of a version as a number, or 0 when the part is not a plain number.
    private static long versionNumber(String part) {
        try {
            return Long.parseLong(part);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private Response versionConfig(Request q) {
        return Response.apiResult("ServerConfig", Json.map("version", "JTAK Server " + api.server.version,
                "api", "3", "hostname", api.hostOf(q)));
    }

    private Response roles(Request q) {
        Identity id = Api.who(q);
        String role = "ROLE_USER";
        if (id.anonymous()) {
            role = "ROLE_ANONYMOUS";
        } else if (id.admin()) {
            role = "ROLE_ADMIN";
        }
        return Response.json(List.of(role));
    }

    private Response clientEndpoints(Request q) {
        Identity id = Api.who(q);
        long secAgo = parseLong(q.query("secAgo"), 0);
        boolean connectedOnly = Boolean.parseBoolean(q.query("showCurrentlyConnectedClients", "false"));
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        Instant cut = secAgo > 0 ? Instant.now().minusSeconds(secAgo) : Instant.EPOCH;
        for (Client c : api.server.broker.clients()) {
            if (c.uid.isEmpty() || !visible(id, c)) {
                continue;
            }
            Map<String, Object> entry = Json.map("callsign", c.callsign, "uid", c.uid, "username", c.identity().name(),
                    "lastEventTime", c.lastSeen.toString(), "lastStatus", "Connected");
            putTeamAndRole(entry, c.team, c.role);
            out.put(c.uid, entry);
        }
        if (!connectedOnly) {
            for (History.Entry e : api.server.history.latestAll()) {
                CotEvent ev = e.event();
                if (out.containsKey(ev.uid) || !org.jtak.core.Broker.isSa(ev) || e.received().isBefore(cut)
                        || !(id.admin() || e.readers() == null && receives(id, e.groups()))) {
                    continue;
                }
                Map<String, Object> entry = Json.map("callsign", ev.callsign(), "uid", ev.uid, "username", "",
                        "lastEventTime", e.received().toString(), "lastStatus", "Disconnected");
                putTeamAndRole(entry, ev.groupName(), ev.groupRole());
                out.put(ev.uid, entry);
            }
        }
        return Response.apiResult("com.bbn.marti.remote.ClientEndpoint", new ArrayList<>(out.values()));
    }

    // Adds the team color and role from the contact's position report, leaving out the ones it never sent.
    private static void putTeamAndRole(Map<String, Object> entry, String team, String role) {
        if (team != null && !team.isEmpty()) {
            entry.put("team", team);
        }
        if (role != null && !role.isEmpty()) {
            entry.put("role", role);
        }
    }

    // True when the contact's reports reach the viewer, so contact lists match what the viewer's stream delivers.
    private static boolean visible(Identity id, Client c) {
        return id.admin() || c.identity().canReach(id);
    }

    // True when a report sent to these groups reaches the viewer.
    private static boolean receives(Identity id, java.util.Set<String> groups) {
        return id.admin() || groups.isEmpty() || groups.stream().anyMatch(id.outGroups()::contains);
    }

    private Response contacts(Request q) {
        Identity id = Api.who(q);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Client c : api.server.broker.clients()) {
            if (c.uid.isEmpty() || !visible(id, c)) {
                continue;
            }
            out.add(Json.map("filterGroups", new ArrayList<>(c.identity().inGroups()), "notes", c.identity().name(),
                    "callsign", c.callsign, "team", c.team.isEmpty() ? "Cyan" : c.team,
                    "role", c.role.isEmpty() ? "Team Member" : c.role, "takv", c.takv, "uid", c.uid));
        }
        return Response.json(out);
    }

    // The day a group was made, which is today for a group only named in the settings.
    private static String createdDay(Map<String, Object> group) {
        if (group == null) {
            return LocalDate.now(ZoneOffset.UTC).toString();
        }
        Instant created = CotEvent.timeOrNull(Json.str(group, "created", ""));
        return created == null ? "" : LocalDate.ofInstant(created, ZoneOffset.UTC).toString();
    }

    private Map<String, Object> groupJson(String name, String direction) {
        Map<String, Object> g = api.server.directory.group(name);
        return Json.map("name", name, "direction", direction, "created", createdDay(g), "type", "SYSTEM",
                "bitpos", Math.max(0, api.server.directory.groupNames().indexOf(name)), "active", true,
                "description", g == null ? "" : Json.str(g, "description", ""));
    }

    private Response groups(Request q) {
        Identity id = Api.who(q);
        List<Map<String, Object>> out = new ArrayList<>();
        for (String g : id.inGroups()) {
            out.add(groupJson(g, "IN"));
        }
        for (String g : id.outGroups()) {
            out.add(groupJson(g, "OUT"));
        }
        for (String direction : List.of("IN", "OUT")) {
            for (String g : id.switchedOff(direction)) {
                Map<String, Object> off = groupJson(g, direction);
                off.put("active", false);
                out.add(off);
            }
        }
        return Response.apiResult("com.bbn.marti.remote.groups.Group", out);
    }

    private Response group(Request q) {
        String name = q.param("name");
        if (!api.server.directory.groupNames().contains(name)) {
            return Response.json(404, Json.map("error", "no such group"));
        }
        String dir = q.param("direction").equalsIgnoreCase("IN") ? "IN" : "OUT";
        return Response.apiResult("com.bbn.marti.remote.groups.Group", groupJson(name, dir));
    }

    private Response groupMembers(Request q) {
        String filter = q.query("groupNameFilter", "");
        Identity id = Api.who(q);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Directory.User u : api.server.directory.users()) {
            for (String g : u.inGroups()) {
                if ((filter.isEmpty() || g.contains(filter)) && (id.admin() || id.allGroups().contains(g))) {
                    out.add(Json.map("username", u.name(), "group", g));
                }
            }
        }
        return Response.apiResult("GroupMember", out);
    }

    private Response usersAll(Request q) {
        Identity id = Api.who(q);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Client c : api.server.broker.clients()) {
            if (!visible(id, c)) {
                continue;
            }
            out.add(Json.map("connectionId", c.id, "username", c.identity().name(), "callsign", c.callsign,
                    "uid", c.uid, "address", id.admin() ? c.remote : "", "kind", c.kind));
        }
        return Response.json(out);
    }

    private Response userByConnection(Request q) {
        Client c = api.server.broker.byId(q.param("connectionId"));
        if (c == null) {
            return Response.text(404, "no such connection");
        }
        return Response.json(Json.map("connectionId", c.id, "username", c.identity().name(),
                "groups", new ArrayList<>(c.identity().allGroups())));
    }

    private Response cotXml(Request q) {
        History.Entry e = api.server.history.latest(q.param("uid"));
        if (e == null || !Api.mayRead(Api.who(q), e)) {
            return Response.text(404, "no event with that uid");
        }
        return Response.xml(e.event().toXmlString());
    }

    private Response cotXmlAll(Request q) throws Exception {
        String uid = q.param("uid");
        Identity id = Api.who(q);
        Instant end = parseTime(q.query("end"), Instant.now());
        Instant start;
        long secago = parseLong(q.query("secago"), 0);
        if (secago > 0) {
            start = end.minusSeconds(secago);
        } else {
            start = parseTime(q.query("start"), end.minus(Duration.ofDays(1)));
        }
        List<History.Entry> list = api.server.history.search(start, end,
                rec -> uid.equals(Json.str(rec, "uid", "")) && Api.mayReadRecord(id, rec),
                MAX_EVENTS_PER_UID);
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><events>");
        for (History.Entry e : list) {
            e.event().toXml().write(b);
        }
        return Response.xml(b.append("</events>").toString());
    }

    private Response cotSa(Request q) {
        Identity id = Api.who(q);
        double left = parseDouble(q.query("left"), -180);
        double right = parseDouble(q.query("right"), 180);
        double bottom = parseDouble(q.query("bottom"), -org.jtak.util.Geo.MAX_LATITUDE_DEGREES);
        double top = parseDouble(q.query("top"), org.jtak.util.Geo.MAX_LATITUDE_DEGREES);
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><events>");
        for (Message m : api.server.broker.latest()) {
            CotEvent e = m.event;
            if (e.lat >= bottom && e.lat <= top && e.lon >= left && e.lon <= right
                    && (m.visibleTo(id))) {
                e.toXml().write(b);
            }
        }
        return Response.xml(b.append("</events>").toString());
    }

    private Response matchUid(Request q) {
        String s = q.query("search", "").toLowerCase(java.util.Locale.ROOT);
        Identity id = Api.who(q);
        List<String> out = new ArrayList<>();
        for (History.Entry e : api.server.history.latestAll()) {
            if (e.event().uid.toLowerCase(java.util.Locale.ROOT).contains(s)
                    && Api.mayRead(id, e)) {
                out.add(e.event().uid);
            }
        }
        return Response.json(out);
    }

    private Response uidSearch(Request q) {
        Identity id = Api.who(q);
        Instant start = parseTime(q.query("startDate"), Instant.EPOCH);
        Instant end = parseTime(q.query("endDate"), Instant.now());
        List<Map<String, Object>> out = new ArrayList<>();
        for (History.Entry e : api.server.history.latestAll()) {
            if (e.received().isBefore(start) || e.received().isAfter(end)
                    || !Api.mayRead(id, e)) {
                continue;
            }
            out.add(Json.map("uid", e.event().uid, "callsign", e.event().callsign(), "type", e.event().type,
                    "time", e.received().toString()));
        }
        return Response.apiResult("UidResult", out);
    }

    private Response postCot(Request q) throws Exception {
        Identity id = Api.who(q);
        CotEvent e = CotEvent.parse(q.body(api.config().maxMessageBytes));
        Message m = new Message(e, null, api.sendGroups(id));
        api.server.broker.publish(m);
        return Response.empty(200);
    }

    private Response repeaterList(Request q) {
        List<Map<String, Object>> out = new ArrayList<>();
        Identity id = Api.who(q);
        for (Message m : api.server.broker.repeating()) {
            if (m.visibleTo(id)) {
                out.add(Json.map("uid", m.event.uid, "cotType", m.event.type, "callsign", m.event.callsign(),
                        "dateTimeActivated", m.event.time.toString(), "repeatType", "EMERGENCY",
                        "xml", m.event.toXmlString()));
            }
        }
        return Response.json(out);
    }

    static long parseLong(String s, long def) {
        if (s == null || s.isBlank()) {
            return def;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            throw new HttpException(400, "expected a number but got " + s);
        }
    }

    static double parseDouble(String s, double def) {
        if (s == null || s.isBlank()) {
            return def;
        }
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            throw new HttpException(400, "expected a number but got " + s);
        }
    }

    static Instant parseTime(String s, Instant def) {
        if (s == null || s.isBlank()) {
            return def;
        }
        Instant t = CotEvent.time(s.trim());
        if (t.equals(Instant.EPOCH)) {
            throw new HttpException(400, "bad time " + s);
        }
        return t;
    }
}
