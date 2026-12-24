package org.jtak.api;

import org.jtak.Config;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Inputs;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.util.Json;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.USER;

/** Streaming inputs, data feeds, predicate feeds and the messaging settings that go with them. */
final class InputRoutes {
    private static final int DEFAULT_HISTORY_DAYS = 7;
    private final Api api;

    InputRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("GET", "/Marti/api/inputs", ADMIN, this::inputs);
        r.add("POST", "/Marti/api/inputs", ADMIN, q -> saveInput(q, null));
        r.add("GET", "/Marti/api/inputs/config", ADMIN, this::messagingConfig);
        r.add("PUT", "/Marti/api/inputs/config", ADMIN, this::messagingConfig);
        r.add("GET", "/Marti/api/inputs/storeForwardChat/enabled", USER,
                q -> Response.apiResult("java.lang.Boolean", api.config().storeForwardChat));
        r.add("PUT", "/Marti/api/inputs/storeForwardChat/enable", ADMIN, q -> storeForward(true));
        r.add("PUT", "/Marti/api/inputs/storeForwardChat/disable", ADMIN, q -> storeForward(false));
        r.add("GET", "/Marti/api/inputs/{name}", ADMIN, this::input);
        r.add("PUT", "/Marti/api/inputs/{name}", ADMIN, q -> saveInput(q, q.param("name")));
        r.add("DELETE", "/Marti/api/inputs/{name}", ADMIN, this::deleteInput);
        r.add("GET", "/Marti/api/database/cotCount", ADMIN, q -> Response.apiResult("java.util.Map",
                Json.map("cotEvents", api.server.history.latestAll().size(), "cotImages", 0)));

        r.add("GET", "/Marti/api/datafeeds", USER, this::feeds);
        r.add("POST", "/Marti/api/datafeeds", ADMIN, q -> saveFeed(q, null));
        r.add("GET", "/Marti/api/datafeeds/{name}", USER, this::feed);
        r.add("PUT", "/Marti/api/datafeeds/{name}", ADMIN, q -> saveFeed(q, q.param("name")));
        r.add("DELETE", "/Marti/api/datafeeds/{name}", ADMIN, this::deleteFeed);
        r.add("POST", "/Marti/api/datafeeds/predicate", ADMIN, this::savePredicate);
        r.add("PUT", "/Marti/api/datafeeds/predicate", ADMIN, this::savePredicate);
        r.add("GET", "/Marti/api/datafeeds/predicate/{uuid}", USER, this::predicate);
        r.add("DELETE", "/Marti/api/datafeeds/predicate/{uuid}", ADMIN, this::deletePredicate);
        r.add("GET", "/Marti/api/datafeeds/{uuid}/cots_types", USER, this::feedTypes);
        r.add("GET", "/Marti/api/datafeeds/{uuid}/cots/{type}", USER, this::feedCots);
        r.add("GET", "/Marti/api/datafeeds/stats", USER, q -> stats(q, null));
        r.add("GET", "/Marti/api/datafeeds/stats/{uuid}", USER, q -> stats(q, q.param("uuid")));
        r.add("GET", "/Marti/api/datafeeds/bounds/polygon", USER, this::inPolygon);
        r.add("POST", "/Marti/api/datafeeds/bounds/polygon", USER, this::inPolygon);
        r.add("GET", "/Marti/api/datafeeds/bounds/{bbox}", USER, this::inBounds);
    }

    private Inputs in() {
        return api.server.inputs;
    }

    private static Response error(int status, String msg) {
        return Response.json(status, Json.map("version", "3", "type", "error", "data", msg));
    }


    // Inputs.

    private static String upper(String s) {
        return s.toUpperCase(Locale.ROOT);
    }

    private Map<String, Object> inputJson(Map<String, Object> d) {
        List<String> groups = Json.strings(d, "filterGroups");
        String proto = Json.str(d, "protocol", "tcp");
        String auth = proto.equals("tls") || proto.equals("ssl") ? "X_509" : "ANONYMOUS";
        return Json.map("name", Json.str(d, "name", ""), "protocol", proto, "port", Json.num(d, "port", 0),
                "group", Json.str(d, "group", ""), "iface", Json.str(d, "iface", ""), "auth", auth,
                "archive", Json.bool(d, "archive", true), "archiveOnly", Json.bool(d, "archiveOnly", false),
                "anongroup", groups.isEmpty() && auth.equals("ANONYMOUS"), "coreVersion", Json.num(d, "coreVersion", 2),
                "filtergroup", groups, "enabled", Json.bool(d, "enabled", true));
    }

    private List<Map<String, Object>> metrics(boolean excludeFeeds) {
        Config c = api.config();
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, long[]> counts = new LinkedHashMap<>();
        for (Client cl : api.server.broker.clients()) {
            long[] v = counts.computeIfAbsent(cl.kind, k -> new long[2]);
            v[0]++;
            v[1] += cl.received.get();
        }
        String anonAuth = c.allowAnonymous ? "ANONYMOUS" : "FILE";
        Object[][] core = {{"stdtcp", "tcp", c.tcpPort, "tcp", anonAuth}, {"stdssl", "tls", c.tlsPort, "tls", "X_509"},
                {"stdudp", "udp", c.udpPort, "udp", "ANONYMOUS"}};
        for (Object[] k : core) {
            if ((int) k[2] <= 0) {
                continue;
            }
            long[] v = counts.getOrDefault((String) k[3], new long[2]);
            out.add(Json.map("id", k[0], "input", Json.map("name", k[0], "protocol", k[1], "port", k[2], "auth", k[4],
                    "archive", c.historyDays != 0, "anongroup", c.allowAnonymous, "coreVersion", 2,
                    "filtergroup", List.of(), "builtIn", true), "numClients", v[0], "messagesReceived", v[1],
                    "readsReceived", v[1], "bytesRecieved", 0, "running", true));
        }
        for (Map<String, Object> d : in().all()) {
            if (excludeFeeds && Inputs.isFeed(d) || "Predicate".equalsIgnoreCase(Json.str(d, "type", ""))) {
                continue;
            }
            Inputs.Stats st = in().stats(d);
            Map<String, Object> m = Json.map("id", Json.str(d, "name", ""), "input", inputJson(d),
                    "numClients", st.clients.get(), "messagesReceived", st.messages.get(),
                    "readsReceived", st.messages.get(), "bytesRecieved", st.bytes.get(), "running", in().running(d));
            if (Inputs.isFeed(d)) {
                m.put("dataFeedUuid", Json.str(d, "uuid", ""));
            }
            if (!st.error().isEmpty()) {
                m.put("error", st.error());
            }
            out.add(m);
        }
        return out;
    }

    private Response inputs(Request q) {
        return Response.apiResult("com.bbn.marti.remote.InputMetric",
                metrics("true".equalsIgnoreCase(q.query("excludeDataFeeds", ""))));
    }

    private Response input(Request q) {
        String name = q.param("name");
        for (Map<String, Object> m : metrics(false)) {
            if (name.equals(m.get("id"))) {
                return Response.apiResult("com.bbn.marti.remote.InputMetric", m);
            }
        }
        return error(404, "no such input");
    }

    /** Copies the fields an input or feed body may set onto a definition. */
    private static void apply(Map<String, Object> body, Map<String, Object> d) {
        String name = Json.str(body, "name", Json.str(body, "_name", ""));
        if (!name.isEmpty()) {
            d.put("name", name.strip());
        }
        if (org.jtak.core.Inputs.isFeed(d)) {
            String type = Json.str(body, "type", "");
            for (String t : List.of("Streaming", "Plugin", "API", "Federation", "Predicate")) {
                if (t.equalsIgnoreCase(type)) {
                    d.put("type", t);
                }
            }
        }
        if (!Json.str(body, "protocol", "").isEmpty()) {
            String p = Json.str(body, "protocol", "").toLowerCase(Locale.ROOT);
            d.put("protocol", p.equals("multicast") ? "mcast" : p);
        }
        if (Json.num(body, "port", 0) != 0) {
            d.put("port", Json.num(body, "port", 0));
        }
        for (String k : List.of("group", "iface")) {
            if (body.containsKey(k)) {
                d.put(k, Json.str(body, k, ""));
            }
        }
        for (String k : List.of("archive", "archiveOnly", "sync", "enabled", "federated")) {
            if (body.get(k) instanceof Boolean b) {
                d.put(k, b);
            }
        }
        if (body.containsKey("coreVersion")) {
            d.put("coreVersion", Json.num(body, "coreVersion", 2));
        }
        List<String> groups = new ArrayList<>(Json.strings(body, "filtergroup"));
        groups.addAll(Json.strings(body, "filterGroups"));
        if (body.containsKey("filtergroup") || body.containsKey("filterGroups")) {
            d.put("filterGroups", new ArrayList<>(new LinkedHashSet<>(groups)));
        }
        List<String> tags = new ArrayList<>(Json.strings(body, "tag"));
        tags.addAll(Json.strings(body, "tags"));
        if (body.containsKey("tag") || body.containsKey("tags")) {
            d.put("tags", new ArrayList<>(new LinkedHashSet<>(tags)));
        }
        if ("x509".equalsIgnoreCase(Json.str(body, "auth", "").replace("_", ""))) {
            String p = Json.str(d, "protocol", "tcp");
            if (!p.equals("tls") && !p.equals("ssl")) {
                d.put("protocol", "tls");
            }
        }
    }

    private Map<String, Object> body(Request q) throws IOException {
        try {
            return Json.parseObject(q.bodyText());
        } catch (Json.ParseException e) {
            // Callers answer a body that is not JSON with a bad request.
            return null;
        }
    }

    private Response saveInput(Request q, String existing) throws IOException {
        Map<String, Object> b = body(q);
        if (b == null) {
            return error(400, "expected an input");
        }
        Map<String, Object> d;
        String replacing = null;
        if (existing != null) {
            Map<String, Object> old = in().find(existing, false);
            if (old == null) {
                return error(404, "no such input");
            }
            d = new LinkedHashMap<>(old);
            replacing = Inputs.keyOf(old);
        } else {
            d = Json.map("kind", "input", "protocol", "tcp", "archive", true, "enabled", true,
                    "filterGroups", new ArrayList<>());
            String n = Json.str(b, "name", Json.str(b, "_name", ""));
            if (in().find(n, false) != null || List.of("stdtcp", "stdssl", "stdudp").contains(n)) {
                return error(400, "an input with that name already exists");
            }
        }
        apply(b, d);
        String problem = in().validate(d, replacing);
        if (problem != null) {
            return error(400, problem);
        }
        return Response.apiResult("com.bbn.marti.config.Input", inputJson(in().save(d, replacing)));
    }

    private Response deleteInput(Request q) {
        Map<String, Object> d = in().find(q.param("name"), false);
        if (d == null) {
            return error(404, "no such input");
        }
        in().delete(d);
        return Response.empty(200);
    }

    private Response messagingConfig(Request q) throws IOException {
        if (q.method.equals("PUT")) {
            Map<String, Object> b = body(q);
            if (b == null) {
                return error(400, "expected messaging settings");
            }
            Config c = api.editableConfig();
            if (b.get("latestSA") instanceof Boolean v) {
                c.sendLatestSa = v;
            }
            if (b.get("archive") instanceof Boolean v) {
                int days = c.historyDays == 0 ? DEFAULT_HISTORY_DAYS : c.historyDays;
                c.historyDays = v ? days : 0;
            }
            api.server.updateConfig(c);
        }
        Config c = api.config();
        return Response.json(Json.map("latestSA", c.sendLatestSa, "archive", c.historyDays != 0, "numDbConnections", 0,
                "numAutoDbConnections", 0, "connectionPoolAutoSize", true, "dbUsername", "", "dbPassword", "",
                "dbUrl", "embedded", "sslEnabled", false));
    }

    private Response storeForward(boolean on) throws IOException {
        Config c = api.editableConfig();
        c.storeForwardChat = on;
        api.server.updateConfig(c);
        return Response.apiResult("java.lang.Boolean", on);
    }

    // Data feeds.

    private boolean feedVisible(Identity id, Map<String, Object> d) {
        List<String> groups = Json.strings(d, "filterGroups");
        if (id.admin() || groups.isEmpty()) {
            return true;
        }
        for (String g : groups) {
            if (id.allGroups().contains(g)) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Object> feedJson(Map<String, Object> d) {
        boolean predicate = "Predicate".equalsIgnoreCase(Json.str(d, "type", ""));
        String proto = Json.str(d, "protocol", "");
        String auth = "ANONYMOUS";
        if (predicate) {
            auth = Json.str(d, "authType", "ANONYMOUS");
        } else if (proto.equals("tls") || proto.equals("ssl")) {
            auth = "X_509";
        }
        List<String> groups = Json.strings(d, "filterGroups");
        Inputs.Stats st = in().stats(d);
        Map<String, Object> out = Json.map("uuid", Json.str(d, "uuid", ""), "name", Json.str(d, "name", ""),
                "type", predicate ? "Predicate" : Json.str(d, "type", "Streaming"), "tags", Json.strings(d, "tags"), "auth", upper(auth),
                "authRequired", auth.equals("X_509"), "archive", Json.bool(d, "archive", true),
                "anongroup", groups.isEmpty(), "archiveOnly", Json.bool(d, "archiveOnly", false),
                "sync", Json.bool(d, "sync", true), "coreVersion", 2, "filterGroups", groups,
                "syncCacheRetentionSeconds", 3600, "federated", Json.bool(d, "federated", false),
                "binaryPayloadWebsocketOnly", false, "enabled", Json.bool(d, "enabled", true),
                "messages", st.messages.get());
        if (!predicate) {
            out.put("port", Json.num(d, "port", 0));
            out.put("protocol", proto);
            out.put("group", Json.str(d, "group", ""));
            out.put("iface", Json.str(d, "iface", ""));
        } else {
            out.put("predicateLang", Json.str(d, "predicateLang", ""));
            out.put("dataSourceEndpoint", Json.str(d, "dataSourceEndpoint", ""));
            out.put("predicate", Json.str(d, "predicate", ""));
        }
        if (st.last() != null) {
            out.put("lastSeen", org.jtak.core.Missions.iso(st.last()));
        }
        if (!st.error().isEmpty()) {
            out.put("error", st.error());
        }
        return out;
    }

    private Response feeds(Request q) {
        Identity id = Api.who(q);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> d : in().feeds()) {
            if (feedVisible(id, d)) {
                out.add(feedJson(d));
            }
        }
        return Response.apiResult("tak.server.feeds.DataFeed", out);
    }

    private Map<String, Object> visibleFeed(Request q, String key) {
        Map<String, Object> d = in().find(key == null ? "" : key, true);
        return d != null && feedVisible(Api.who(q), d) ? d : null;
    }

    private Response feed(Request q) {
        Map<String, Object> d = visibleFeed(q, q.param("name"));
        return d == null ? error(404, "no such data feed") : Response.apiResult("tak.server.feeds.DataFeed", feedJson(d));
    }

    private Response saveFeed(Request q, String existing) throws IOException {
        Map<String, Object> b = body(q);
        if (b == null) {
            return error(400, "expected a data feed");
        }
        Map<String, Object> d;
        String replacing = null;
        if (existing != null) {
            Map<String, Object> old = in().find(existing, true);
            if (old == null) {
                return error(404, "no such data feed");
            }
            d = new LinkedHashMap<>(old);
            replacing = Inputs.keyOf(old);
        } else {
            String n = Json.str(b, "name", Json.str(b, "_name", ""));
            if (n.isBlank()) {
                return error(400, "expected a data feed with a name");
            }
            if (in().find(n, true) != null) {
                return error(400, "a data feed with that name already exists");
            }
            String uuid = Json.str(b, "uuid", "");
            d = Json.map("kind", "feed", "uuid", uuid.isEmpty() ? CotEvent.newUid() : uuid, "type", "Streaming",
                    "protocol", "tcp", "archive", true, "sync", true, "enabled", true, "tags", new ArrayList<>(),
                    "filterGroups", new ArrayList<>());
        }
        apply(b, d);
        String problem = in().validate(d, replacing);
        if (problem != null) {
            return error(400, problem);
        }
        return Response.apiResult("tak.server.feeds.DataFeed", feedJson(in().save(d, replacing)));
    }

    private Response deleteFeed(Request q) {
        Map<String, Object> d = in().find(q.param("name"), true);
        if (d == null) {
            return error(404, "no such data feed");
        }
        in().delete(d);
        return Response.empty(200);
    }

    private Response savePredicate(Request q) throws IOException {
        Map<String, Object> b = body(q);
        if (b == null || Json.str(b, "name", "").isBlank()) {
            return error(400, "expected a predicate data feed with a name");
        }
        String uuid = Json.str(b, "uuid", "");
        Map<String, Object> old = uuid.isEmpty() ? null : in().find(uuid, true);
        Map<String, Object> d = old != null ? new LinkedHashMap<>(old)
                : Json.map("kind", "feed", "uuid", uuid.isEmpty() ? CotEvent.newUid() : uuid, "type", "Predicate",
                "archive", true, "sync", true, "enabled", true);
        apply(b, d);
        for (String k : List.of("predicateLang", "dataSourceEndpoint", "predicate", "authType")) {
            if (b.containsKey(k)) {
                d.put(k, Json.str(b, k, ""));
            }
        }
        String problem = in().validate(d, old == null ? null : Inputs.keyOf(old));
        if (problem != null) {
            return error(400, problem);
        }
        return Response.apiResult("tak.server.feeds.PredicateDataFeed",
                feedJson(in().save(d, old == null ? null : Inputs.keyOf(old))));
    }

    private Map<String, Object> predicateFeed(Request q) {
        Map<String, Object> d = visibleFeed(q, q.param("uuid"));
        return d != null && "Predicate".equalsIgnoreCase(Json.str(d, "type", "")) ? d : null;
    }

    private Response predicate(Request q) {
        Map<String, Object> d = predicateFeed(q);
        return d == null ? error(404, "no such predicate feed")
                : Response.apiResult("tak.server.feeds.PredicateDataFeed", feedJson(d));
    }

    private Response deletePredicate(Request q) {
        Map<String, Object> d = predicateFeed(q);
        if (d == null) {
            return error(404, "no such predicate feed");
        }
        in().delete(d);
        return Response.empty(200);
    }

    private Response feedTypes(Request q) {
        Map<String, Object> d = visibleFeed(q, q.param("uuid"));
        if (d == null) {
            return error(404, "no such data feed");
        }
        Set<String> types = new TreeSet<>();
        for (Message m : in().stats(d).cached()) {
            types.add(m.event.type);
        }
        return Response.apiResult("tak.server.feeds.DataFeed", new ArrayList<>(types));
    }

    private Response feedCots(Request q) {
        Map<String, Object> d = visibleFeed(q, q.param("uuid"));
        if (d == null) {
            return error(404, "no such data feed");
        }
        String type = q.param("type");
        List<String> out = new ArrayList<>();
        for (Message m : in().stats(d).cached()) {
            if (type.equals("all") || m.event.type.startsWith(type)) {
                out.add(m.event.toXmlString());
            }
        }
        return Response.apiResult("tak.server.feeds.DataFeed", out);
    }

    private Response stats(Request q, String uuid) {
        if (uuid != null) {
            Map<String, Object> d = visibleFeed(q, uuid);
            return d == null ? error(404, "no such data feed")
                    : Response.apiResult("tak.server.feeds.DataFeedStats", in().stats(d).json(Json.str(d, "uuid", "")));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> d : in().feeds()) {
            if (feedVisible(Api.who(q), d)) {
                out.add(in().stats(d).json(Json.str(d, "uuid", "")));
            }
        }
        return Response.apiResult("tak.server.feeds.DataFeedStats", out);
    }

    private Response inBounds(Request q) {
        String[] parts = q.param("bbox").split(",");
        if (parts.length != 4) {
            return Response.json(400, Json.map("version", "3", "type", "tak.server.feeds.DataFeed", "data", List.of()));
        }
        double[] v = new double[4];
        try {
            for (int k = 0; k < 4; k++) {
                v[k] = Double.parseDouble(parts[k].strip());
            }
        } catch (NumberFormatException e) {
            return Response.json(400, Json.map("version", "3", "type", "tak.server.feeds.DataFeed", "data", List.of()));
        }
        double maxLat = v[0];
        double minLon = v[1];
        double minLat = v[2];
        double maxLon = v[3];
        return Response.apiResult("tak.server.feeds.DataFeed", feedsWhere(Api.who(q),
                e -> e.lat >= minLat && e.lat <= maxLat && e.lon >= minLon && e.lon <= maxLon));
    }

    private Response inPolygon(Request q) throws IOException {
        List<String> points = new ArrayList<>(q.query.getOrDefault("polygon", List.of()));
        points.addAll(q.query.getOrDefault("points", List.of()));
        if (points.isEmpty() && q.method.equals("POST")) {
            points.add(q.bodyText());
        }
        double[][] poly = parsePolygon(MissionLayers.polygonParam(points));
        if (poly == null) {
            return error(400, "expected a polygon of at least three lon,lat points");
        }
        return Response.apiResult("tak.server.feeds.DataFeed", feedsWhere(Api.who(q), e -> inside(e.lat, e.lon, poly)));
    }

    private List<String> feedsWhere(Identity id, java.util.function.Predicate<CotEvent> test) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> d : in().feeds()) {
            if (!feedVisible(id, d)) {
                continue;
            }
            for (Message m : in().stats(d).cached()) {
                if (test.test(m.event)) {
                    out.add(Json.str(d, "uuid", ""));
                    break;
                }
            }
        }
        return out;
    }

    /** Parses a WKT style polygon of lon and lat pairs joined by commas into lat and lon pairs. */
    static double[][] parsePolygon(String s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        String[] pts = s.split(",");
        if (pts.length < 3) {
            return null;
        }
        double[][] out = new double[pts.length][];
        for (int k = 0; k < pts.length; k++) {
            String[] xy = pts[k].strip().split("\\s+");
            if (xy.length != 2) {
                return null;
            }
            try {
                out[k] = new double[] {Double.parseDouble(xy[1]), Double.parseDouble(xy[0])};
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out;
    }

    static boolean inside(double lat, double lon, double[][] poly) {
        boolean in = false;
        for (int i = 0, j = poly.length - 1; i < poly.length; j = i++) {
            double yi = poly[i][0];
            double xi = poly[i][1];
            double yj = poly[j][0];
            double xj = poly[j][1];
            if ((yi > lat) != (yj > lat) && lon < (xj - xi) * (lat - yi) / (yj - yi) + xi) {
                in = !in;
            }
        }
        return in;
    }
}
