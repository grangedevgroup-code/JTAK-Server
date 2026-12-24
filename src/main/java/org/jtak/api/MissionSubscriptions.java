package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Missions;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.store.History;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The mission API's subscriptions, roles and contacts. */
final class MissionSubscriptions {
    private final Api api;
    private final MissionRoutes missions;

    MissionSubscriptions(Api api, MissionRoutes missions) {
        this.api = api;
        this.missions = missions;
    }

    Response subscribe(Request q, MissionRoutes.Target t) {
        Identity id = Api.who(q);
        Map<String, Object> m = missions.loadListed(q, t);
        String uid = MissionRoutes.first(q.query("uid"), q.query("clientUid"), missions.callerUid(q));
        if (uid.isEmpty()) {
            return MissionRoutes.error(400, "uid is required");
        }
        if (!missions.hasTokenFor(q, m) && missions.ownSub(q, m, uid) == null && !id.admin()) {
            Response refusal = missions.refusal(q, m, uid);
            if (refusal != null) {
                return refusal;
            }
        }
        m = missions.ms().update(MissionRoutes.name(m), x -> {
            if (missions.callerSub(q, x, uid) == null) {
                String role = Missions.normalizeRole(Json.str(x, "defaultRole", ""));
                for (Map<String, Object> inv : Missions.list(x, "invites")) {
                    if (missions.invites.inviteMatches(inv, uid, id) && !Json.str(inv, "role", "").isEmpty()) {
                        role = Missions.normalizeRole(Json.str(inv, "role", ""));
                    }
                }
                List<Map<String, Object>> subs = Missions.list(x, "subs");
                Map<String, Object> waiting = unclaimedSub(x, uid);
                if (waiting != null) {
                    role = MissionRoutes.first(Missions.normalizeRole(Json.str(waiting, "role", "")), role);
                    subs.remove(waiting);
                }
                subs.add(Json.map("clientUid", uid, "username", id.name(), "role", role,
                        "created", Instant.now().toString()));
            }
            Missions.list(x, "invites").removeIf(inv -> !isShared(inv) && missions.invites.inviteMatches(inv, uid, id));
        });
        Map<String, Object> sub = missions.callerSub(q, m, uid);
        Instant[] w = MissionRoutes.window(q);
        Map<String, Object> data = Json.map("token", missions.ms().signToken(uid, Json.str(sub, "username", ""), m),
                "clientUid", uid, "username", Json.str(sub, "username", ""),
                "createTime", Missions.isoOf(Json.str(sub, "created", "")),
                "role", Missions.roleJson(Json.str(sub, "role", "")),
                "mission", missions.missionJson(Api.who(q), m, new MissionRoutes.Opts(w[0] != null, false, w[0], w[1])));
        MissionRoutes.LOG.info("mission subscription: " + MissionRoutes.name(m) + " client " + uid + " user " + id.name());
        return MissionRoutes.created(Response.apiResult("com.bbn.marti.sync.model.MissionSubscription", data));
    }

    Response subscription(Request q, MissionRoutes.Target t) {
        Map<String, Object> m = missions.loadListed(q, t);
        String uid = MissionRoutes.first(q.query("uid"), missions.callerUid(q));
        Map<String, Object> sub = missions.callerSub(q, m, uid);
        if (sub == null) {
            return MissionRoutes.error(404, "not subscribed");
        }
        String user = Json.str(sub, "username", "");
        String token = missions.mayRead(q, m)
                ? missions.ms().signToken(uid, user, m) : "";
        return Response.apiResult("com.bbn.marti.sync.model.MissionSubscription", Json.map(
                "token", token, "clientUid", uid,
                "username", Json.str(sub, "username", ""), "createTime", Missions.isoOf(Json.str(sub, "created", "")),
                "role", Missions.roleJson(Json.str(sub, "role", ""))));
    }

    Response unsubscribe(Request q, MissionRoutes.Target t) {
        Map<String, Object> m = missions.loadListed(q, t);
        String uid = MissionRoutes.first(q.query("uid"), missions.callerUid(q));
        Map<String, Object> sub = missions.callerSub(q, m, uid);
        if (sub == null) {
            return MissionRoutes.error(404, "not subscribed");
        }
        String user = Json.str(sub, "username", "");
        if (!MissionRoutes.bool(q, "disconnectOnly")) {
            boolean byOther = !user.equalsIgnoreCase(Api.who(q).name());
            missions.ms().update(MissionRoutes.name(m), x -> {
                Missions.list(x, "subs").removeIf(s -> uid.equals(Json.str(s, "clientUid", ""))
                        && user.equalsIgnoreCase(Json.str(s, "username", "")));
                if (byOther) {
                    Missions.endTokens(x);
                }
            });
        }
        return Response.empty(200);
    }

    Response subscriptions(Request q, MissionRoutes.Target t) {
        Set<String> uids = new LinkedHashSet<>();
        Map<String, Object> m = missions.load(q, t);
        for (Map<String, Object> s : Missions.list(m, "subs")) {
            if (missions.showsSubscription(q, m, s)) {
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

    Response roles(Request q, MissionRoutes.Target t) {
        List<Map<String, Object>> data = new ArrayList<>();
        Map<String, Object> m = missions.load(q, t);
        for (Map<String, Object> s : Missions.list(m, "subs")) {
            if (missions.showsSubscription(q, m, s)) {
                data.add(subJson(s));
            }
        }
        return Response.apiResult("MissionSubscription", data);
    }

    Response myRole(Request q, MissionRoutes.Target t) {
        String role = missions.callerRole(q, missions.loadListed(q, t));
        return Response.apiResult("com.bbn.marti.sync.model.MissionRole",
                Missions.roleJson(role.isEmpty() ? Missions.READONLY : role));
    }

    Response setRole(Request q, MissionRoutes.Target t) {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_SET_ROLE");
        String target = q.query("clientUid", "");
        if (target.isEmpty()) {
            return MissionRoutes.error(400, "clientUid is required");
        }
        String raw = q.query("role", "");
        String role = Missions.normalizeRole(raw);
        if (!raw.isEmpty() && role.isEmpty()) {
            return MissionRoutes.error(400, "invalid role");
        }
        String deviceUser = missions.invites.deviceUser(target);
        m = missions.ms().update(MissionRoutes.name(m), x -> {
            List<Map<String, Object>> subs = Missions.list(x, "subs");
            List<Map<String, Object>> invites = Missions.list(x, "invites");
            invites.removeIf(inv -> "clientuid".equalsIgnoreCase(Json.str(inv, "type", ""))
                    && target.equals(Json.str(inv, "invitee", "")));
            if (raw.isEmpty()) {
                if (subs.removeIf(s -> target.equals(Json.str(s, "clientUid", "")))) {
                    Missions.endTokens(x);
                }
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
                        "creatorUid", missions.callerUid(q), "created", Instant.now().toString()));
            }
        });
        CotEvent e = missions.notices.missionEvent(m, "t-x-m-r", "INVITE", missions.callerUid(q));
        if (!raw.isEmpty()) {
            addRoleXml(e.detail.child("mission"), role);
        }
        missions.notices.sendToUid(target, e);
        return Response.empty(200);
    }

    Response setSubscriptionRoles(Request q, MissionRoutes.Target t, String body) {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_SET_ROLE");
        if (!(Json.parse(body) instanceof List<?> raw)) {
            return MissionRoutes.error(400, "expected a JSON list of mission subscriptions");
        }
        List<String[]> changes = new ArrayList<>();
        for (Object o : raw) {
            if (!(o instanceof Map<?, ?> e)) {
                return MissionRoutes.error(400, "expected a JSON list of mission subscriptions");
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
                return MissionRoutes.error(400, "invalid role for " + MissionRoutes.first(uid, user));
            }
            changes.add(new String[] {uid, user, role});
        }
        List<String[]> told = new ArrayList<>();
        m = missions.ms().update(MissionRoutes.name(m), x -> {
            told.clear();
            for (String[] c : changes) {
                for (Map<String, Object> s : Missions.list(x, "subs")) {
                    boolean match = !c[0].isEmpty() ? c[0].equals(Json.str(s, "clientUid", ""))
                            : !c[1].isEmpty() && c[1].equalsIgnoreCase(Json.str(s, "username", ""));
                    if (match) {
                        s.put("role", c[2]);
                        told.add(new String[] {Json.str(s, "clientUid", ""), c[2]});
                    }
                }
            }
        });
        for (String[] c : told) {
            CotEvent e = missions.notices.missionEvent(m, "t-x-m-r", "INVITE", MissionRoutes.first(q.query("creatorUid"), missions.callerUid(q)));
            addRoleXml(e.detail.child("mission"), c[1]);
            missions.notices.sendToUid(c[0], e);
        }
        return Response.empty(200);
    }

    // An invitation to a group or team stays for its other members after one of them joins.
    private static boolean isShared(Map<String, Object> invitation) {
        String type = Json.str(invitation, "type", "");
        return type.equalsIgnoreCase("group") || type.equalsIgnoreCase("team");
    }

    static void addRoleXml(Xml mission, String role) {
        Xml rn = mission.add("role").attr("type", role);
        Xml perms = rn.add("permissions");
        for (String p : Missions.permissions(role)) {
            perms.add("permission").attr("type", p);
        }
    }

    Response allSubscriptions(Request q) {
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> m : missions.ms().all()) {
            if (!MissionRoutes.visible(Api.who(q), m) || !missions.mayRead(q, m)) {
                continue;
            }
            for (Map<String, Object> s : Missions.list(m, "subs")) {
                if (!missions.showsSubscription(q, m, s)) {
                    continue;
                }
                Map<String, Object> j = subJson(s);
                j.put("missionName", MissionRoutes.name(m));
                j.put("missionGuid", Json.str(m, "guid", ""));
                data.add(j);
            }
        }
        return Response.apiResult("MissionSubscription", data);
    }

    Response allSubscriptionsGuid(Request q) {
        if (!Api.who(q).admin()) {
            return MissionRoutes.error(403, "administrators only");
        }
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> m : missions.ms().all()) {
            for (Map<String, Object> s : Missions.list(m, "subs")) {
                data.add(Json.map("missionName", MissionRoutes.name(m), "missionGuid", Json.str(m, "guid", ""),
                        "clientUid", Json.str(s, "clientUid", ""), "username", Json.str(s, "username", "")));
            }
        }
        return Response.apiResult("MissionSubscription", data);
    }

    Response contacts(Request q, MissionRoutes.Target t) {
        List<Map<String, Object>> data = new ArrayList<>();
        Set<String> listed = new HashSet<>();
        Map<String, Object> m = missions.load(q, t);
        for (Map<String, Object> s : Missions.list(m, "subs")) {
            String uid = Json.str(s, "clientUid", "");
            if (!missions.showsSubscription(q, m, s) || !listed.add(uid)) {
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

    Response token(Request q, MissionRoutes.Target t) {
        Map<String, Object> m = missions.loadListed(q, t);
        Response refusal = missions.hasJoined(q, m) ? null : missions.refusal(q, m, missions.callerUid(q));
        if (refusal != null) {
            return refusal;
        }
        return MissionRoutes.created(Response.apiResult("java.lang.String",
                missions.ms().signToken(CotEvent.newUid(), "", m)));
    }

    // A subscription that an older server version gave a device before anyone subscribed it, or null.
    private static Map<String, Object> unclaimedSub(Map<String, Object> m, String uid) {
        for (Map<String, Object> s : Missions.list(m, "subs")) {
            if (uid.equals(Json.str(s, "clientUid", "")) && Json.str(s, "username", "").isEmpty()) {
                return s;
            }
        }
        return null;
    }
}
