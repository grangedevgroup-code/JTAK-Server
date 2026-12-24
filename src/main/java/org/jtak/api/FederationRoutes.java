package org.jtak.api;

import org.jtak.auth.Directory;
import org.jtak.fed.FedConfig;
import org.jtak.fed.Federation;
import org.jtak.http.HttpException;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Json;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.jtak.api.Api.ADMIN;

/** The official federation management API: federates, their groups and CAs, outgoing links and settings. */
final class FederationRoutes {
    // Durations above this are milliseconds sent by older clients instead of days.
    private static final double MAX_DURATION_DAYS = 1e6;

    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(FederationRoutes.class.getName());

    private static final String FEDERATE = "com.bbn.marti.config.Federation$Federate";
    private static final String OUTGOING = "com.bbn.marti.network.OutgoingConnectionSummary";

    private final Api api;

    FederationRoutes(Api api) {
        this.api = api;
    }

    private Federation fed() {
        return api.server.federation;
    }

    void register(Router r) {
        r.add("GET", "/api/fedhub/policy", ADMIN, q -> Response.json(api.server.federation.hub().policy()));
        r.add("PUT", "/api/fedhub/policy", ADMIN, this::putHubPolicy);
        r.add("GET", "/api/fedhub/connections", ADMIN, q -> Response.json(api.server.federation.hub().connections()));
        r.add("GET", "/api/fedhub/groups", ADMIN, q -> Response.json(api.server.federation.hub().groups()));
        r.add("POST", "/api/fedhub/nodes/{id}/tokens", ADMIN, this::hubToken);
        r.add("DELETE", "/api/fedhub/nodes/{id}/tokens/{token}", ADMIN, q -> {
            if (!api.server.federation.hub().deleteToken(q.param("id"), q.param("token"))) {
                return Response.json(404, Json.map("error", "No token with that id in that token group."));
            }
            return Response.json(Json.map("ok", true));
        });
        r.add(
                "GET",
                "/Marti/api/federates",
                ADMIN,
                q ->
                        Response.apiResult(
                                FEDERATE,
                                allFederates().stream()
                                        .map(FederationRoutes::federateJson)
                                        .toList()));
        r.add("GET", "/Marti/api/federatedetails/{id}", ADMIN, q -> {
            Map<String, Object> f = record(q.param("id"));
            return f == null ? Response.text(404, "no such federate") : Response.apiResult(FEDERATE, federateJson(f));
        });
        r.add("PUT", "/Marti/api/federatedetails", ADMIN, this::putDetails);
        r.add("DELETE", "/Marti/api/federatedetails/{federateId}", ADMIN, this::deleteFederate);
        r.add("GET", "/Marti/api/federategroups/{federateId}", ADMIN, q -> {
            Map<String, Object> f = recordOrEmpty(q.param("federateId"));
            return Response.apiResult("com.bbn.marti.network.FederateGroupAssociation",
                    assoc(Json.str(f, "id", q.param("federateId")), "federateId", Json.strings(f, "inboundGroups"), Json.strings(f, "outboundGroups")));
        });
        r.add("POST", "/Marti/api/federategroups", ADMIN, this::addGroup);
        r.add("DELETE", "/Marti/api/federategroups/{federateId}", ADMIN, this::removeGroup);
        r.add("POST", "/Marti/api/federategroupconfig", ADMIN, q -> Response.empty(200));
        for (String m : List.of("GET", "POST", "DELETE")) {
            r.add(m, "/Marti/api/federategroupsmap/{federateId}", ADMIN, this::groupMap);
            r.add(m, "/Marti/api/federate-outbound-groups-hop-limit/{federateId}", ADMIN, this::hopLimits);
        }
        r.add("GET", "/Marti/api/federateremotegroups/{federateId}", ADMIN, this::remoteGroups);
        r.add("GET", "/Marti/api/federatecontacts/{federateId}", ADMIN, q -> Response.apiResult("com.bbn.marti.remote.RemoteContact",
                fed().contacts(q.param("federateId"))));
        r.add("PUT", "/Marti/api/federatemissions/{federateId}", ADMIN, this::missions);

        r.add("GET", "/Marti/api/federatecagroups/{caId}", ADMIN, q -> {
            Map<String, Object> ca = FedConfig.federateCa(fed().config.snapshot(), q.param("caId"));
            Map<String, Object> c = ca == null ? Map.of() : ca;
            return Response.apiResult("com.bbn.marti.network.FederateCAGroupAssociation",
                    assoc(q.param("caId"), "caId", Json.strings(c, "inboundGroups"), Json.strings(c, "outboundGroups")));
        });
        r.add("POST", "/Marti/api/federatecagroups", ADMIN, this::addCaGroup);
        r.add("DELETE", "/Marti/api/federatecagroups/{caId}", ADMIN, this::removeCaGroup);
        r.add("POST", "/Marti/api/federatecahops", ADMIN, this::caHops);
        r.add("POST", "/Marti/api/federatecatokenauth", ADMIN, this::caTokenAuth);
        r.add("POST", "/Marti/api/generateFederationJwtToken", ADMIN, q -> generateToken(q, false));
        r.add("POST", "/Marti/api/generateAndSaveFederationJwtToken", ADMIN, q -> generateToken(q, true));
        r.add("GET", "/Marti/api/federatecertificates", ADMIN, q -> certificates());
        r.add("POST", "/Marti/api/federatecertificates", ADMIN, this::addCertificate);
        r.add("DELETE", "/Marti/api/federatecertificates/{fingerprint}", ADMIN, this::deleteCertificate);

        r.add("GET", "/Marti/api/outgoingconnections", ADMIN, q -> {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> o : Json.objects(fed().config.snapshot(), "outgoing")) {
                out.add(outgoingJson(o));
            }
            return Response.apiResult(OUTGOING, out);
        });
        r.add("POST", "/Marti/api/outgoingconnections", ADMIN, q -> saveOutgoing(q, true));
        r.add("PUT", "/Marti/api/outgoingconnections", ADMIN, q -> saveOutgoing(q, false));
        r.add("GET", "/Marti/api/outgoingconnections/{name}", ADMIN, q -> {
            Map<String, Object> o = FedConfig.outgoing(fed().config.snapshot(), q.param("name"));
            return o == null ? Response.text(404, "no outgoing connection with that name") : Response.apiResult(OUTGOING, outgoingJson(o));
        });
        r.add("DELETE", "/Marti/api/outgoingconnections/{name}", ADMIN, this::deleteOutgoing);
        r.add("GET", "/Marti/api/outgoingconnectionstatus/{name}", ADMIN, this::outgoingStatus);
        r.add("POST", "/Marti/api/outgoingconnectionstatus/{name}", ADMIN, this::outgoingStatus);

        r.add("GET", "/Marti/api/fednum", ADMIN, q -> Response.apiResult("java.lang.Integer", fed().connectedCount()));
        r.add("GET", "/Marti/api/activeconnections", ADMIN, q -> Response.apiResult("com.bbn.marti.remote.ConnectionInfo", fed().connections()));
        r.add("GET", "/Marti/api/clearFederationEvents", ADMIN, q -> {
            for (Map<String, Object> s : fed().seenFederates()) {
                if (!Json.str(s, "lastDisconnected", "").isEmpty()) {
                    fed().forgetSeen(Json.str(s, "id", ""));
                }
            }
            return Response.empty(200);
        });
        r.add("GET", "/Marti/api/cadownloadenabled", ADMIN, q -> Response.apiResult("java.lang.Boolean",
                Json.bool(fed().config.snapshot(), "caDownload", false)));
        r.add("GET", "/Marti/api/federationconfig", ADMIN, q -> Response.apiResult("com.bbn.marti.remote.FederationConfigInfo", configJson()));
        r.add("PUT", "/Marti/api/federationconfig", ADMIN, this::putConfig);
        r.add("GET", "/Marti/api/federationconfig/verify", ADMIN, q -> Response.apiResult("java.lang.Boolean", verify()));
    }

    // Helpers.

    private Map<String, Object> change(Consumer<Map<String, Object>> fn) throws IOException {
        Map<String, Object> out = fed().config.update(fn);
        fed().apply();
        return out;
    }

    private Map<String, Object> body(Request q) throws IOException {
        String t = q.bodyText().strip();
        if (t.isEmpty()) {
            return new LinkedHashMap<>();
        }
        try {
            return Json.parseObject(t);
        } catch (Json.ParseException e) {
            throw new HttpException(400, "expected a JSON object");
        }
    }

    private static String group(String g) {
        if (!Directory.validGroup(g)) {
            throw new HttpException(400, "bad group name");
        }
        return g;
    }

    private List<Map<String, Object>> allFederates() {
        Map<String, Object> c = fed().config.snapshot();
        List<Map<String, Object>> out = new ArrayList<>(Json.objects(c, "federates"));
        Set<String> have = new HashSet<>();
        for (Map<String, Object> f : out) {
            have.add(FedConfig.norm(Json.str(f, "id", "")));
            have.add(Json.str(f, "name", "").toLowerCase(Locale.ROOT));
        }
        for (Map<String, Object> s : fed().seenFederates()) {
            String id = Json.str(s, "id", "");
            if (!have.contains(FedConfig.norm(id)) && !have.contains(Json.str(s, "name", "").toLowerCase(Locale.ROOT))) {
                out.add(Json.map("id", id, "name", Json.str(s, "name", id)));
            }
        }
        out.sort(Comparator.comparing(f -> Json.str(f, "name", "")));
        return out;
    }

    /** A federate's settings, or a record made from a federate that connected but has no settings yet. */
    private Map<String, Object> record(String id) {
        Map<String, Object> f = FedConfig.federate(fed().config.snapshot(), id, id);
        if (f != null) {
            return f;
        }
        for (Map<String, Object> s : fed().seenFederates()) {
            String sid = Json.str(s, "id", "");
            if (sid.equals(id)
                    || FedConfig.norm(sid).equals(FedConfig.norm(id))
                    || Json.str(s, "name", "").equalsIgnoreCase(id)) {
                return Json.map("id", sid, "name", Json.str(s, "name", sid));
            }
        }
        return null;
    }

    private Map<String, Object> recordOrEmpty(String id) {
        Map<String, Object> f = record(id);
        return f == null ? Json.map("id", id, "name", id) : f;
    }

    /** Changes the federate with this id, adding it to the settings first when it has none. */
    private Map<String, Object> updateFederate(String id, Consumer<Map<String, Object>> fn) throws IOException {
        Map<String, Object> base = recordOrEmpty(id);
        Map<String, Object>[] out = newResult();
        change(c -> {
            Map<String, Object> f = FedConfig.federate(c, Json.str(base, "id", id), Json.str(base, "name", id));
            if (f == null) {
                f = new LinkedHashMap<>(base);
                FedConfig.list(c, "federates").add(f);
            }
            fn.accept(f);
            out[0] = f;
        });
        return out[0];
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object>[] newResult() {
        return (Map<String, Object>[]) new Map<?, ?>[1];
    }

    private static List<String> strs(Map<String, Object> m, String k) {
        return new ArrayList<>(Json.strings(m, k));
    }

    private static Map<String, Object> federateJson(Map<String, Object> f) {
        List<String> mapping = new ArrayList<>();
        Map<String, Object> gm = Json.obj(f, "groupMap");
        for (String remote : gm.keySet()) {
            for (String local : Json.strings(gm, remote)) {
                mapping.add(remote + ":" + local);
            }
        }
        mapping.sort(null);
        List<Map<String, Object>> hops = new ArrayList<>();
        Map<String, Object> hl = Json.obj(f, "groupHopLimits");
        for (String g : hl.keySet()) {
            hops.add(Json.map("groupName", g, "hopLimit", Json.num(hl, g, 0)));
        }
        List<Map<String, Object>> missions = new ArrayList<>();
        Map<String, Object> ms = Json.obj(f, "missions");
        for (String n : ms.keySet()) {
            missions.add(Json.map("name", n, "enabled", Json.bool(ms, n, true)));
        }
        return Json.map("id", Json.str(f, "id", ""), "name", Json.str(f, "name", ""), "notes", Json.str(f, "notes", ""),
                "shareAlerts", !Json.bool(f, "noAlerts", false), "archive", !Json.bool(f, "noArchive", false),
                "federatedGroupMapping", !gm.isEmpty(), "automaticGroupMapping", Json.bool(f, "automaticGroupMapping", false),
                "maxHops", Json.num(f, "maxHops", 0), "useGroupHopLimiting", Json.bool(f, "useGroupHopLimiting", false),
                "fallbackWhenNoGroupMappings", Json.bool(f, "fallbackWhenNoGroupMappings", false),
                "tokenFederate", Json.bool(f, "tokenFederate", false), "tokenExpiration", Json.num(f, "tokenExpiration", 0),
                "inboundGroup", Json.strings(f, "inboundGroups"), "outboundGroup", Json.strings(f, "outboundGroups"),
                "inboundGroupMapping", mapping, "outboundGroupHopLimit", hops,
                "missionFederateDefault", Json.bool(f, "missionsDefault", true), "mission", missions,
                "enabled", !Json.bool(f, "disabled", false));
    }

    private static List<Map<String, Object>> assoc(String id, String key, List<String> in, List<String> out) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (String g : in) {
            list.add(Json.map(key, id, "group", g, "direction", "INBOUND"));
        }
        for (String g : out) {
            list.add(Json.map(key, id, "group", g, "direction", "OUTBOUND"));
        }
        return list;
    }

    private static boolean[] direction(String v) {
        return switch (v == null ? "" : v.toUpperCase(Locale.ROOT)) {
            case "IN", "INBOUND" -> new boolean[] {true, false};
            case "OUT", "OUTBOUND" -> new boolean[] {false, true};
            default -> new boolean[] {true, true};
        };
    }

    private static void addTo(Map<String, Object> m, String key, String v) {
        List<String> l = strs(m, key);
        if (!l.contains(v)) {
            l.add(v);
        }
        m.put(key, l);
    }

    private static void removeFrom(Map<String, Object> m, String key, String v) {
        List<String> l = strs(m, key);
        l.remove(v);
        m.put(key, l);
    }

    // Federates.

    private Response putDetails(Request q) throws IOException {
        Map<String, Object> b = body(q);
        String id = Json.str(b, "id", "");
        if (id.isEmpty()) {
            return Response.text(400, "expected a federate with an id");
        }
        for (String g : Json.strings(b, "inboundGroup")) {
            group(g);
        }
        for (String g : Json.strings(b, "outboundGroup")) {
            group(g);
        }
        Map<String, Object> f = updateFederate(id, x -> {
            if (b.containsKey("name")) {
                x.put("name", Json.str(b, "name", ""));
            }
            if (b.containsKey("notes")) {
                x.put("notes", Json.str(b, "notes", ""));
            }
            if (b.containsKey("shareAlerts")) {
                x.put("noAlerts", !Json.bool(b, "shareAlerts", true));
            }
            if (b.containsKey("archive")) {
                x.put("noArchive", !Json.bool(b, "archive", true));
            }
            if (b.containsKey("automaticGroupMapping")) {
                x.put("automaticGroupMapping", Json.bool(b, "automaticGroupMapping", false));
            }
            if (b.containsKey("federatedGroupMapping") && !Json.bool(b, "federatedGroupMapping", true)) {
                x.remove("groupMap");
            }
            if (b.containsKey("maxHops")) {
                x.put("maxHops", Math.max(0, Json.num(b, "maxHops", 0)));
            }
            if (b.containsKey("useGroupHopLimiting")) {
                x.put("useGroupHopLimiting", Json.bool(b, "useGroupHopLimiting", false));
            }
            if (b.containsKey("fallbackWhenNoGroupMappings")) {
                x.put("fallbackWhenNoGroupMappings", Json.bool(b, "fallbackWhenNoGroupMappings", false));
            }
            if (b.containsKey("enabled")) {
                x.put("disabled", !Json.bool(b, "enabled", true));
            }
            if (b.containsKey("inboundGroup")) {
                x.put("inboundGroups", Json.strings(b, "inboundGroup"));
            }
            if (b.containsKey("outboundGroup")) {
                x.put("outboundGroups", Json.strings(b, "outboundGroup"));
            }
            if (b.containsKey("missionFederateDefault")) {
                x.put("missionsDefault", Json.bool(b, "missionFederateDefault", true));
            }
        });
        return Response.apiResult(FEDERATE, federateJson(f));
    }

    private Response deleteFederate(Request q) throws IOException {
        Map<String, Object> f = record(q.param("federateId"));
        if (f == null) {
            return Response.text(404, "no such federate");
        }
        String id = Json.str(f, "id", "");
        String name = Json.str(f, "name", "");
        change(c -> FedConfig.list(c, "federates").removeIf(o -> o instanceof Map<?, ?> m
                && id.equals(m.get("id")) && (!id.isEmpty() || name.equals(m.get("name")))));
        fed().forgetSeen(id);
        return Response.empty(200);
    }

    private Response addGroup(Request q) throws IOException {
        Map<String, Object> b = body(q);
        String id = Json.str(b, "federateId", "");
        if (id.isEmpty()) {
            return Response.text(400, "expected federateId, group and direction");
        }
        String g = group(Json.str(b, "group", ""));
        boolean[] d = direction(Json.str(b, "direction", ""));
        api.server.directory.ensureGroup(g);
        Map<String, Object> f = updateFederate(id, x -> {
            if (d[0]) {
                addTo(x, "inboundGroups", g);
            }
            if (d[1]) {
                addTo(x, "outboundGroups", g);
            }
        });
        return Response.apiResult("com.bbn.marti.network.FederateGroupAssociation",
                assoc(Json.str(f, "id", id), "federateId", Json.strings(f, "inboundGroups"), Json.strings(f, "outboundGroups")));
    }

    private Response removeGroup(Request q) throws IOException {
        boolean[] d = direction(q.query("direction", ""));
        String g = q.query("group", "");
        updateFederate(q.param("federateId"), x -> {
            if (d[0]) {
                removeFrom(x, "inboundGroups", g);
            }
            if (d[1]) {
                removeFrom(x, "outboundGroups", g);
            }
        });
        return Response.empty(200);
    }

    private Response groupMap(Request q) throws IOException {
        String id = q.param("federateId");
        if (!q.method.equals("GET")) {
            String remote = q.query("remoteGroup", "");
            String local = q.query("localGroup", "");
            boolean post = q.method.equals("POST");
            if (remote.isEmpty() || post && !Directory.validGroup(local)) {
                return Response.text(400, "remoteGroup and localGroup are required");
            }
            if (post) {
                api.server.directory.ensureGroup(local);
            }
            updateFederate(id, x -> {
                Map<String, Object> gm = new LinkedHashMap<>(Json.obj(x, "groupMap"));
                List<String> locals = strs(gm, remote);
                if (post) {
                    if (!locals.contains(local)) {
                        locals.add(local);
                    }
                } else if (local.isEmpty()) {
                    locals.clear();
                } else {
                    locals.remove(local);
                }
                if (locals.isEmpty()) {
                    gm.remove(remote);
                } else {
                    gm.put(remote, locals);
                }
                x.put("groupMap", gm);
            });
        }
        return Response.apiResult("java.util.Map", Json.obj(recordOrEmpty(id), "groupMap"));
    }

    private Response hopLimits(Request q) throws IOException {
        String id = q.param("federateId");
        if (q.method.equals("POST")) {
            Map<String, Object> raw = body(q);
            Map<String, Long> limits = new LinkedHashMap<>();
            String g = Json.str(raw, "groupName", Json.str(raw, "group", ""));
            if (!g.isEmpty()) {
                limits.put(group(g), Json.num(raw, "hopLimit", 0));
            } else {
                for (String k : raw.keySet()) {
                    limits.put(group(k), Json.num(raw, k, 0));
                }
            }
            if (limits.isEmpty()) {
                return Response.text(400, "expected a groupName and hopLimit");
            }
            updateFederate(id, x -> {
                Map<String, Object> hl = new LinkedHashMap<>(Json.obj(x, "groupHopLimits"));
                hl.putAll(limits);
                x.put("groupHopLimits", hl);
                x.put("useGroupHopLimiting", true);
            });
        } else if (q.method.equals("DELETE")) {
            String g = q.query("group", "");
            updateFederate(id, x -> {
                Map<String, Object> hl = new LinkedHashMap<>(Json.obj(x, "groupHopLimits"));
                hl.remove(g);
                x.put("groupHopLimits", hl);
            });
        }
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, Object> hl = Json.obj(recordOrEmpty(id), "groupHopLimits");
        for (String g : hl.keySet()) {
            out.add(Json.map("groupName", g, "hopLimit", Json.num(hl, g, 0)));
        }
        return Response.apiResult("com.bbn.marti.config.Federation$Federate$OutboundGroupHopLimit", out);
    }

    private Response remoteGroups(Request q) {
        Map<String, Object> f = record(q.param("federateId"));
        List<String> out = new ArrayList<>();
        if (f != null) {
            String id = Json.str(f, "id", "");
            for (Map<String, Object> s : fed().seenFederates()) {
                if (Json.str(s, "id", "").equals(id) || Json.str(s, "id", "").equals("link:" + Json.str(f, "name", ""))) {
                    out.addAll(Json.strings(s, "remoteGroups"));
                }
            }
        }
        return Response.apiResult("java.lang.String", out);
    }

    private Response missions(Request q) throws IOException {
        Map<String, Object> b = body(q);
        Map<String, Object> f = updateFederate(q.param("federateId"), x -> {
            if (b.containsKey("missionFederateDefault")) {
                x.put("missionsDefault", Json.bool(b, "missionFederateDefault", true));
            }
            Map<String, Object> ms = new LinkedHashMap<>();
            for (Map<String, Object> m : Json.objects(b, "missions")) {
                ms.put(Json.str(m, "name", ""), Json.bool(m, "enabled", true));
            }
            x.put("missions", ms);
        });
        return Response.apiResult(FEDERATE, federateJson(f));
    }

    // Federate CAs.

    private void updateCa(String fp, Consumer<Map<String, Object>> fn) throws IOException {
        String n = FedConfig.norm(fp);
        if (n.isEmpty() || !n.matches("[0-9a-f]{16,128}")) {
            throw new HttpException(400, "caId must be a certificate fingerprint");
        }
        change(c -> {
            Map<String, Object> ca = FedConfig.federateCa(c, n);
            if (ca == null) {
                ca = Json.map("fingerprint", n);
                FedConfig.list(c, "federateCAs").add(ca);
            }
            fn.accept(ca);
        });
    }

    private Response addCaGroup(Request q) throws IOException {
        Map<String, Object> b = body(q);
        String g = group(Json.str(b, "group", ""));
        boolean[] d = direction(Json.str(b, "direction", ""));
        api.server.directory.ensureGroup(g);
        updateCa(Json.str(b, "caId", ""), ca -> {
            if (d[0]) {
                addTo(ca, "inboundGroups", g);
            }
            if (d[1]) {
                addTo(ca, "outboundGroups", g);
            }
        });
        return Response.empty(200);
    }

    private Response removeCaGroup(Request q) throws IOException {
        boolean[] d = direction(q.query("direction", ""));
        String g = q.query("group", "");
        updateCa(q.param("caId"), ca -> {
            if (d[0]) {
                removeFrom(ca, "inboundGroups", g);
            }
            if (d[1]) {
                removeFrom(ca, "outboundGroups", g);
            }
        });
        return Response.empty(200);
    }

    private Response caHops(Request q) throws IOException {
        Map<String, Object> b = body(q);
        long hops = Json.num(b, "maxHops", -1);
        if (hops < 0 || hops > 100) {
            return Response.text(400, "maxHops must be 0 to 100");
        }
        updateCa(Json.str(b, "caId", ""), ca -> ca.put("maxHops", hops));
        return Response.empty(200);
    }

    private Response caTokenAuth(Request q) throws IOException {
        Map<String, Object> b = body(q);
        double d = Json.dbl(b, "tokenAuthDuration", 0);
        long days = d > MAX_DURATION_DAYS ? (long) (d / java.time.Duration.ofDays(1).toMillis()) : (long) d;
        updateCa(Json.str(b, "caId", ""), ca -> {
            ca.put("allowTokenAuth", Json.bool(b, "allowTokenAuth", false));
            ca.put("tokenAuthDays", Math.max(0, days));
        });
        return Response.empty(200);
    }

    /** Signs a federation token and, when saving, lets a token federate with that name connect with it. */
    private Response generateToken(Request q, boolean save) throws IOException {
        Map<String, Object> b = body(q);
        Map<String, Object> attrs = Json.obj(b, "attributes");
        String name = Json.str(attrs, "name", Json.str(b, "name", "")).strip();
        if (name.isEmpty() || name.length() > 100 || !name.matches("[A-Za-z0-9 ._@()-]+")) {
            return Response.text(400, "a token name is required: letters, digits, space, dot, dash, underscore, parentheses or @");
        }
        long expMs = Json.num(b, "expiration", -1);
        if (expMs > 0 && expMs <= System.currentTimeMillis()) {
            return Response.text(400, "expiration must be in the future, in milliseconds since 1970, or -1 for never");
        }
        long exp = expMs > 0 ? expMs / 1000 : 0;
        String token = fed().tokens().sign(name, "", "", exp);
        if (save) {
            change(c -> {
                Map<String, Object> f = FedConfig.federate(c, "", name);
                if (f == null) {
                    f = Json.map("id", "token:" + name, "name", name);
                    FedConfig.list(c, "federates").add(f);
                }
                f.put("tokenFederate", true);
                f.put("tokenExpiration", exp);
            });
        }
        return Response.apiResult("tak.server.federation.jwt.JwtTokenResponseModel", Json.map("token", token, "expiration", expMs > 0 ? expMs : -1));
    }

    private Response certificates() {
        Map<String, Object> c = fed().config.snapshot();
        List<Map<String, Object>> out = new ArrayList<>();
        for (X509Certificate cert : fed().trustedCas()) {
            String fp = CertAuthority.fingerprint(cert);
            Map<String, Object> ca = FedConfig.federateCa(c, fp);
            Map<String, Object> cc = ca == null ? Map.of() : ca;
            out.add(Json.map("fingerprint", FedConfig.colon(fp), "subjectDn", cert.getSubjectX500Principal().getName(),
                    "issuerDn", cert.getIssuerX500Principal().getName(), "serialNumber", cert.getSerialNumber().toString(),
                    "notBefore", cert.getNotBefore().toInstant().toString(), "notAfter", cert.getNotAfter().toInstant().toString(),
                    "maxHops", Json.num(cc, "maxHops", 0), "allowTokenAuth", Json.bool(cc, "allowTokenAuth", false),
                    "tokenAuthDuration", Json.num(cc, "tokenAuthDays", 0)));
        }
        return Response.apiResult("com.bbn.marti.network.FederationApi.CertificateSummary", out);
    }

    private Response addCertificate(Request q) throws IOException {
        byte[] data;
        try (InputStream in = SyncRoutes.openUpload(q).in()) {
            data = in.readNBytes(1 << 20);
        }
        List<X509Certificate> certs;
        try {
            String text = new String(data, StandardCharsets.UTF_8);
            certs = text.contains("-----BEGIN") ? Pem.readCertificates(text) : List.of(CertAuthority.parse(data));
        } catch (GeneralSecurityException | RuntimeException e) {
            return Response.text(400, "upload a PEM or DER certificate");
        }
        if (certs.isEmpty()) {
            return Response.text(400, "upload a PEM or DER certificate");
        }
        List<String> added = new ArrayList<>();
        Set<String> have = new HashSet<>();
        for (X509Certificate x : fed().trustedCas()) {
            have.add(FedConfig.norm(CertAuthority.fingerprint(x)));
        }
        change(c -> {
            List<Object> list = FedConfig.list(c, "trustedCAs");
            for (X509Certificate x : certs) {
                String fp = FedConfig.norm(CertAuthority.fingerprint(x));
                if (have.add(fp)) {
                    list.add(Pem.certificate(x));
                    added.add(FedConfig.colon(fp));
                }
            }
        });
        return Response.apiResult("java.lang.String", added);
    }

    private Response deleteCertificate(Request q) throws IOException {
        String fp = FedConfig.norm(q.param("fingerprint"));
        boolean[] removed = {false};
        change(c -> {
            List<Object> keep = new ArrayList<>();
            for (Object pem : FedConfig.list(c, "trustedCAs")) {
                try {
                    List<X509Certificate> certs = Pem.readCertificates(String.valueOf(pem));
                    if (certs.size() == 1
                            && FedConfig.norm(CertAuthority.fingerprint(certs.getFirst()))
                                    .equals(fp)) {
                        removed[0] = true;
                        continue;
                    }
                } catch (GeneralSecurityException | RuntimeException e) {
                    keep.add(pem);
                    continue;
                }
                keep.add(pem);
            }
            c.put("trustedCAs", keep);
            FedConfig.list(c, "federateCAs")
                    .removeIf(o ->
                            o instanceof Map<?, ?> m
                                    && fp.equals(
                                            FedConfig.norm(String.valueOf(m.get("fingerprint")))));
        });
        return removed[0] ? Response.empty(200) : Response.text(404, "no trusted certificate with that fingerprint");
    }

    // Outgoing links.

    private Map<String, Object> outgoingJson(Map<String, Object> o) {
        int ver = (int) Json.num(o, "protocolVersion", 1);
        Map<String, Object> oc =
                Json.map(
                        "displayName",
                        Json.str(o, "name", ""),
                        "address",
                        Json.str(o, "address", ""),
                        "port",
                        Json.num(
                                o,
                                "port",
                                ver == 1
                                        ? org.jtak.fed.FedConfig.DEFAULT_V1_PORT
                                        : org.jtak.fed.FedConfig.DEFAULT_V2_PORT),
                        "enabled",
                        Json.bool(o, "enabled", true),
                        "protocolVersion",
                        ver,
                        "reconnectInterval",
                        Json.num(
                                o,
                                "reconnectInterval",
                                org.jtak.fed.FedConfig.DEFAULT_RECONNECT_SECONDS),
                        "maxRetries",
                        Json.num(o, "maxRetries", 0),
                        "unlimitedRetries",
                        Json.num(o, "maxRetries", 0) <= 0,
                        "fallback",
                        Json.str(o, "fallback", ""),
                        "useToken",
                        !Json.str(o, "token", "").isEmpty(),
                        "tokenType",
                        "",
                        "tls",
                        true);
        Map<String, Object> st = Json.bool(o, "enabled", true) ? fed().linkStatus(Json.str(o, "name", ""))
                : Json.map("connectionStatusValue", "DISABLED");
        return Json.map("outgoingConnection", oc, "connectionInfoSummary", st);
    }

    private Response saveOutgoing(Request q, boolean create) throws IOException {
        Map<String, Object> b = body(q);
        String name = Json.str(b, "displayName", Json.str(b, "name", "")).strip();
        if (name.isEmpty() || name.length() > 100 || !name.matches("[A-Za-z0-9 ._@-]+")) {
            return Response.text(400, "displayName is required: letters, digits, space, dot, dash, underscore or @");
        }
        String address = Json.str(b, "address", "").strip();
        if (!address.isEmpty() && !address.matches("[A-Za-z0-9.:\\[\\]_-]{1,255}")) {
            return Response.text(400, "address must be a host name or IP address");
        }
        long port = Json.num(b, "port", 0);
        if (port < 0 || port > org.jtak.net.Ports.MAX_PORT) {
            return Response.text(400, "port must be 1 to 65535");
        }
        Map<String, Object> existing = FedConfig.outgoing(fed().config.snapshot(), name);
        long ver = Json.num(b, "protocolVersion", existing == null ? 1 : Json.num(existing, "protocolVersion", 1));
        if (ver != 1 && ver != 2) {
            return Response.text(400, "protocolVersion must be 1 or 2");
        }
        if (create && existing != null) {
            return Response.text(409, "an outgoing connection named " + name + " already exists");
        }
        if (!create && existing == null) {
            return Response.text(404, "no outgoing connection with that name");
        }
        if (existing == null && address.isEmpty()) {
            return Response.text(400, "address is required");
        }
        Map<String, Object> saved =
                change(c -> {
                    Map<String, Object> o = FedConfig.outgoing(c, name);
                    if (o == null) {
                        o = Json.map("name", name, "enabled", true);
                        FedConfig.list(c, "outgoing").add(o);
                    }
                    if (!address.isEmpty()) {
                        o.put("address", address);
                    }
                    o.put("protocolVersion", ver);
                    int defaultPort =
                            ver == 1
                                    ? org.jtak.fed.FedConfig.DEFAULT_V1_PORT
                                    : org.jtak.fed.FedConfig.DEFAULT_V2_PORT;
                    o.put("port", port > 0 ? port : Json.num(o, "port", defaultPort));
                    if (b.containsKey("enabled")) {
                        o.put("enabled", Json.bool(b, "enabled", true));
                    }
                    if (b.containsKey("reconnectInterval")) {
                        o.put(
                                "reconnectInterval",
                                Math.max(
                                        1,
                                        Json.num(
                                                b,
                                                "reconnectInterval",
                                                org.jtak.fed.FedConfig.DEFAULT_RECONNECT_SECONDS)));
                    }
                    if (b.containsKey("maxRetries")) {
                        o.put("maxRetries", Math.max(0, Json.num(b, "maxRetries", 0)));
                    }
                    if (b.containsKey("groups")) {
                        o.put("groups", Json.strings(b, "groups"));
                    }
                    if (b.containsKey("useToken") && !Json.bool(b, "useToken", false)) {
                        o.remove("token");
                    } else if (Json.bool(b, "useToken", false)
                            || !Json.str(b, "connectionToken", "").isBlank()) {
                        String t = Json.str(b, "connectionToken", "").strip();
                        o.put("token", t.isEmpty() ? "auto" : t);
                    }
                });
        return Response.apiResult(OUTGOING, outgoingJson(FedConfig.outgoing(saved, name)));
    }

    private Response deleteOutgoing(Request q) throws IOException {
        String name = q.param("name");
        if (FedConfig.outgoing(fed().config.snapshot(), name) == null) {
            return Response.text(404, "no outgoing connection with that name");
        }
        change(c -> FedConfig.list(c, "outgoing").removeIf(o -> o instanceof Map<?, ?> m && name.equals(m.get("name"))));
        return Response.empty(200);
    }

    private Response outgoingStatus(Request q) throws IOException {
        String name = q.param("name");
        if (FedConfig.outgoing(fed().config.snapshot(), name) == null) {
            return Response.text(404, "no outgoing connection with that name");
        }
        if (q.method.equals("POST")) {
            boolean on = "true".equalsIgnoreCase(q.query("newStatus", ""));
            change(c -> FedConfig.outgoing(c, name).put("enabled", on));
        }
        Map<String, Object> o = FedConfig.outgoing(fed().config.snapshot(), name);
        String state = Json.bool(o, "enabled", true) ? Json.str(fed().linkStatus(name), "connectionStatusValue", "DISABLED") : "DISABLED";
        return Response.apiResult("java.lang.String", state);
    }

    // Settings.

    private Map<String, Object> configJson() {
        Map<String, Object> c = fed().config.snapshot();
        long v1 = Json.num(c, "v1Port", org.jtak.fed.FedConfig.DEFAULT_V1_PORT);
        long v2 = Json.num(c, "v2Port", org.jtak.fed.FedConfig.DEFAULT_V2_PORT);
        return Json.map(
                "enabled",
                Json.bool(c, "enabled", false),
                "serverPortEnabled",
                v1 > 0,
                "serverPortv1",
                v1 > 0 ? v1 : org.jtak.fed.FedConfig.DEFAULT_V1_PORT,
                "serverPortEnabledv2",
                v2 > 0,
                "serverPortv2",
                v2 > 0 ? v2 : org.jtak.fed.FedConfig.DEFAULT_V2_PORT,
                "tlsVersion",
                "TLSv1.2",
                "webBaseURL",
                "",
                "allowMissionFederation",
                Json.bool(c, "allowMissionFederation", true),
                "allowDataFeedFederation",
                Json.bool(c, "allowDataFeedFederation", true),
                "allowFederatedDelete",
                Json.bool(c, "allowFederatedDelete", false),
                "enableMissionFederationDisruptionTolerance",
                false,
                "missionFederationDisruptionToleranceRecencySeconds",
                0,
                "missionInterval",
                List.of(),
                "coreVersion",
                1,
                "enableDataPackageAndMissionFileFilter",
                false,
                "fileExtension",
                List.of("pref"),
                "maxHops",
                Json.num(c, "maxHops", 4),
                "caDownloadEnabled",
                Json.bool(c, "caDownload", false),
                "federationTokenAuthentication",
                List.of(
                        Json.map(
                                "enabled",
                                Json.bool(Json.obj(c, "tokenAuth"), "enabled", false),
                                "port",
                                Json.num(
                                        Json.obj(c, "tokenAuth"),
                                        "port",
                                        org.jtak.fed.FedConfig.DEFAULT_TOKEN_PORT))),
                "listeningTokenPort",
                fed().tokenPort(),
                "groups",
                Json.strings(c, "groups"),
                "listeningPort",
                fed().port(),
                "listeningPortv2",
                fed().v2Port());
    }

    private Response putConfig(Request q) throws IOException {
        Map<String, Object> b = body(q);
        long v1 = Json.num(b, "serverPortv1", -2);
        if (v1 != -2 && (v1 < 1 || v1 > org.jtak.net.Ports.MAX_PORT)) {
            return Response.text(400, "serverPortv1 must be 1 to 65535");
        }
        long v2 = Json.num(b, "serverPortv2", -2);
        if (v2 != -2 && (v2 < 1 || v2 > org.jtak.net.Ports.MAX_PORT)) {
            return Response.text(400, "serverPortv2 must be 1 to 65535");
        }
        Map<String, Object> tokenAuth = b.get("federationTokenAuthentication") instanceof List<?> l && !l.isEmpty()
                && l.getFirst() instanceof Map<?, ?> ? Json.objects(b, "federationTokenAuthentication").getFirst()
                : Json.obj(b, "federationTokenAuthentication");
        long tokenPort = Json.num(tokenAuth, "port", -2);
        if (tokenPort != -2 && (tokenPort < 1 || tokenPort > org.jtak.net.Ports.MAX_PORT)) {
            return Response.text(400, "the token port must be 1 to 65535");
        }
        long hops = Json.num(b, "maxHops", -2);
        if (hops != -2 && (hops < 1 || hops > 100)) {
            return Response.text(400, "maxHops must be 1 to 100");
        }
        for (String g : Json.strings(b, "groups")) {
            group(g);
        }
        change(c -> {
            if (b.containsKey("enabled")) {
                c.put("enabled", Json.bool(b, "enabled", false));
            }
            if (v1 != -2 && Json.bool(b, "serverPortEnabled", true)) {
                c.put("v1Port", v1);
            }
            if (b.containsKey("serverPortEnabled") && !Json.bool(b, "serverPortEnabled", true)) {
                c.put("v1Port", 0);
            }
            if (v2 != -2 && Json.bool(b, "serverPortEnabledv2", true)) {
                c.put("v2Port", v2);
            }
            if (b.containsKey("serverPortEnabledv2") && !Json.bool(b, "serverPortEnabledv2", true)) {
                c.put("v2Port", 0);
            }
            for (String k : List.of("allowMissionFederation", "allowDataFeedFederation", "allowFederatedDelete")) {
                if (b.containsKey(k)) {
                    c.put(k, Json.bool(b, k, false));
                }
            }
            if (!tokenAuth.isEmpty()) {
                Map<String, Object> t = new java.util.LinkedHashMap<>(Json.obj(c, "tokenAuth"));
                if (tokenAuth.containsKey("enabled")) {
                    t.put("enabled", Json.bool(tokenAuth, "enabled", false));
                }
                if (tokenPort != -2) {
                    t.put("port", tokenPort);
                }
                c.put("tokenAuth", t);
            }
            if (b.containsKey("caDownloadEnabled")) {
                c.put("caDownload", Json.bool(b, "caDownloadEnabled", false));
            }
            if (hops != -2) {
                c.put("maxHops", hops);
            }
            if (b.containsKey("groups") && !Json.strings(b, "groups").isEmpty()) {
                c.put("groups", Json.strings(b, "groups"));
            }
        });
        Map<String, Object> out = configJson();
        out.put("restartRequired", false);
        return Response.apiResult("com.bbn.marti.remote.FederationConfigInfo", out);
    }

    private boolean verify() {
        Map<String, Object> c = fed().config.snapshot();
        return fed().trustedCas().size() == Json.strings(c, "trustedCAs").size();
    }
    private Response putHubPolicy(Request q) throws java.io.IOException {
        Map<String, Object> in;
        try {
            in = Json.parseObject(q.bodyText());
        } catch (RuntimeException e) {
            return Response.json(400, Json.map("error", "Send the federation hub policy as JSON."));
        }
        try {
            Map<String, Object> next = api.server.federation.hub().setPolicy(in);
            LOG.info("federation hub policy updated by " + Api.who(q).name());
            return Response.json(next);
        } catch (IllegalArgumentException e) {
            return Response.json(400, Json.map("error", e.getMessage()));
        }
    }

    private Response hubToken(Request q) throws java.io.IOException {
        Map<String, Object> in;
        try {
            in = q.bodyText().isBlank() ? Map.of() : Json.parseObject(q.bodyText());
        } catch (RuntimeException e) {
            in = Map.of();
        }
        String name = Json.str(in, "name", "").strip();
        if (name.isEmpty()) {
            return Response.json(400, Json.map("error", "Give the token a name."));
        }
        Map<String, Object> out = api.server.federation.hub().createToken(q.param("id"), name, Json.num(in, "expiration", 0));
        if (out == null) {
            return Response.json(404, Json.map("error", "No token group with that id."));
        }
        return Response.json(out);
    }

}
