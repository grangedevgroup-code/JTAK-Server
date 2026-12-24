package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Missions;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.util.Json;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The dashboard's own mission endpoints. */
final class MissionDashboard {
    private final Api api;
    private final MissionRoutes missions;

    MissionDashboard(Api api, MissionRoutes missions) {
        this.api = api;
        this.missions = missions;
    }

    Response dashList(Request q) {
        Identity id = Api.who(q);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> m : missions.ms().all()) {
            if (!MissionRoutes.visible(id, m) || MissionRoutes.sharedContainer(m)) {
                continue;
            }
            Map<String, Object> j = missions.listedJson(q, m);
            j.put("subscribers", Missions.list(m, "subs").size());
            j.put("items", Missions.list(m, "items").size());
            j.put("files", Missions.list(m, "contents").size());
            j.put("changes", Missions.list(m, "changes").size());
            out.add(j);
        }
        return Response.json(out);
    }

    /** Creates a mission from a JSON body by passing its fields to the TAK create call as query parameters. */
    Response dashCreate(Request q) throws IOException {
        Map<String, Object> b = Json.parseObject(q.bodyText());
        String nm = Json.str(b, "name", "").strip();
        if (missions.ms().exists(nm)) {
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
        Response r = missions.create(q, nm);
        if (r.status >= 300) {
            return r;
        }
        Map<String, Object> m = missions.ms().get(nm);
        return Response.json(m == null ? Json.map("name", nm) : missions.missionJson(Api.who(q), m, MissionRoutes.Opts.NONE));
    }

    Response dashGet(Request q) {
        Map<String, Object> m = missions.ms().get(q.param("name"));
        if (m == null || !MissionRoutes.visible(Api.who(q), m)) {
            return Response.json(404, Json.map("error", "mission not found"));
        }
        if (!missions.mayRead(q, m)) {
            return Response.json(403, Json.map("error", "This mission is protected. Ask its owner to invite you."));
        }
        m = MissionRoutes.sharedContainer(m) ? missions.visibleCopy(Api.who(q), m) : m;
        Map<String, Object> j = missions.missionJson(Api.who(q), m, new MissionRoutes.Opts(true, true, null, null));
        List<Map<String, Object>> subs = new ArrayList<>();
        for (Map<String, Object> sub : Missions.list(m, "subs")) {
            if (!missions.showsSubscription(q, m, sub)) {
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

    Response dashDelete(Request q) {
        Identity id = Api.who(q);
        Map<String, Object> m = missions.ms().get(q.param("name"));
        if (m == null || !MissionRoutes.visible(id, m)) {
            return Response.json(404, Json.map("error", "mission not found"));
        }
        if (!id.admin() && (id.anonymous() || !id.name().equals(Json.str(m, "creatorUser", "")))) {
            return Response.json(403, Json.map("error", "only the mission creator or an administrator can delete it"));
        }
        missions.ms().delete(MissionRoutes.name(m));
        MissionRoutes.LOG.info("mission deleted: " + MissionRoutes.name(m) + " by " + id.name());
        missions.notices.notifyAll(m, "t-x-m-d", "DELETE", "");
        missions.fed.deleted(m, "");
        return Response.json(Json.map("ok", true));
    }
}
