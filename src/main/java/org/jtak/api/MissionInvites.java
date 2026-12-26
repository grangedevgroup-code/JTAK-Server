package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.core.Missions;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.store.History;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import java.util.function.BiPredicate;

/** The mission API's invitations. */
final class MissionInvites {
    // The kinds of invitation and how each one knows a connected device it is meant for.
    private static final Map<String, BiPredicate<Client, String>> INVITED = Map.of(
            "clientuid", (device, invitee) -> device.uid.equals(invitee),
            "callsign", (device, invitee) -> device.callsign.equalsIgnoreCase(invitee),
            "username", (device, invitee) -> device.identity().name().equalsIgnoreCase(invitee),
            "group", (device, invitee) -> device.identity().allGroups().contains(invitee),
            "team", (device, invitee) -> device.team.equalsIgnoreCase(invitee));
    private final Api api;
    private final MissionRoutes missions;

    MissionInvites(Api api, MissionRoutes missions) {
        this.api = api;
        this.missions = missions;
    }

    boolean inviteMatches(Map<String, Object> inv, String uid, Identity id) {
        String invitee = Json.str(inv, "invitee", "");
        String owner = api.deviceUser(uid);
        if (!owner.isEmpty() && !id.name().equalsIgnoreCase(owner)) {
            return false;
        }
        switch (Json.str(inv, "type", "").toLowerCase(Locale.ROOT)) {
            case "clientuid" -> {
                String bound = Json.str(inv, "username", "");
                boolean user = bound.isEmpty() || !id.anonymous() && id.name().equalsIgnoreCase(bound);
                return invitee.equals(uid) && user;
            }
            case "callsign" -> {
                History.Entry d = api.server.history.latest(uid);
                return d != null && d.event().callsign().equalsIgnoreCase(invitee);
            }
            case "username" -> {
                return !id.anonymous() && id.name().equalsIgnoreCase(invitee);
            }
            case "group" -> {
                return api.isIn(id, invitee);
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

    boolean isInvited(Map<String, Object> m, String uid, Identity id) {
        for (Map<String, Object> inv : Missions.list(m, "invites")) {
            if (inviteMatches(inv, uid, id)) {
                return true;
            }
        }
        return false;
    }

    Response invite(Request q, MissionRoutes.Target t, String type, String invitee) throws IOException {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_WRITE");
        String creator = missions.callerUid(q);
        List<Map<String, Object>> invites = new ArrayList<>();
        if (type == null) {
            Object v;
            try {
                v = Json.parse(new String(q.body(1 << 20), java.nio.charset.StandardCharsets.UTF_8));
            } catch (Json.ParseException e) {
                v = null;
            }
            if (!(v instanceof List<?> l)) {
                return MissionRoutes.error(400, "expected a JSON list of invitations");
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
            if (!INVITED.containsKey(Json.str(inv, "type", "").toLowerCase(Locale.ROOT))) {
                return MissionRoutes.error(400, "invalid invitation type " + Json.str(inv, "type", ""));
            }
            if (!mayGrant(q, m, Json.str(inv, "role", ""))) {
                return MissionRoutes.error(403, "your mission role does not allow inviting someone as " + Json.str(inv, "role", ""));
            }
        }
        m = missions.ms().update(MissionRoutes.name(m), x -> {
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

    // An invitation may carry a role above the sender's own only when the sender sets roles in this mission.
    private boolean mayGrant(Request q, Map<String, Object> m, String role) {
        String own = missions.callerRole(q, m);
        return role.isEmpty() || Missions.allows(own, "MISSION_SET_ROLE")
                || Missions.permissions(own).containsAll(Missions.permissions(role));
    }

    private void deliverInvite(Map<String, Object> m, Map<String, Object> inv) {
        String role = MissionRoutes.first(Json.str(inv, "role", ""), Missions.normalizeRole(Json.str(m, "defaultRole", "")));
        BiPredicate<Client, String> isInvited = INVITED.get(Json.str(inv, "type", "").toLowerCase(Locale.ROOT));
        String invitee = Json.str(inv, "invitee", "");
        for (Client c : api.server.broker.clients()) {
            String uid = c.uid;
            if (uid.isEmpty()) {
                continue;
            }
            if (isInvited.test(c, invitee)) {
                CotEvent e = missions.notices.missionEvent(m, "t-x-m-i", "INVITE", Json.str(inv, "creatorUid", ""));
                Xml mn = e.detail.child("mission");
                mn.attr("token", missions.ms().signToken(uid, "", m));
                MissionSubscriptions.addRoleXml(mn, role);
                c.send(Message.server(e));
            }
        }
    }

    Response uninvite(Request q, MissionRoutes.Target t, String type, String invitee) {
        Map<String, Object> m = missions.load(q, t);
        missions.require(q, m, "MISSION_WRITE");
        missions.ms().update(MissionRoutes.name(m), x -> Missions.list(x, "invites").removeIf(inv ->
                Json.str(inv, "type", "").equalsIgnoreCase(type) && Json.str(inv, "invitee", "").equals(invitee)));
        return Response.empty(200);
    }

    Response invitations(Request q, MissionRoutes.Target only) {
        Identity id = Api.who(q);
        String uid = q.query("clientUid", "");
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> m : only == null ? missions.ms().all() : Stream.ofNullable(missions.find(only)).toList()) {
            boolean listsOthers = uid.isEmpty() && MissionRoutes.visible(id, m) && missions.mayRead(q, m);
            if (uid.isEmpty() && !MissionRoutes.visible(id, m)) {
                continue;
            }
            for (Map<String, Object> inv : Missions.list(m, "invites")) {
                boolean invited = inviteMatches(inv, uid, id);
                if (!invited && !listsOthers) {
                    continue;
                }
                data.add(Json.map("missionName", MissionRoutes.name(m), "missionGuid", Json.str(m, "guid", ""),
                        "invitee", Json.str(inv, "invitee", ""), "type", Json.str(inv, "type", ""),
                        "role", Missions.roleJson(MissionRoutes.first(Json.str(inv, "role", ""), Json.str(m, "defaultRole", ""))),
                        "creatorUid", Json.str(inv, "creatorUid", ""),
                        "createTime", Missions.isoOf(Json.str(inv, "created", "")),
                        "token", invited
                                ? missions.ms().signToken(uid, "", m) : ""));
            }
        }
        return Response.apiResult("MissionInvitation", data);
    }
}
